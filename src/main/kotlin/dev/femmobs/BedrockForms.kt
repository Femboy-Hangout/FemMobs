package dev.femmobs

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.geysermc.cumulus.form.CustomForm
import org.geysermc.cumulus.form.Form
import org.geysermc.cumulus.form.ModalForm
import org.geysermc.cumulus.form.SimpleForm
import org.geysermc.floodgate.api.FloodgateApi
import org.geysermc.geyser.api.GeyserApi
import java.util.UUID

/**
 * Whether a player is on Bedrock (via Geyser-Spigot or Floodgate). Kept apart from the bridge objects and
 * [BedrockForms], which import Geyser/Floodgate/Cumulus classes: this object only uses Bukkit types in its
 * signatures and checks plugin state before touching any optional bridge, so FemMobs runs fine with Geyser only,
 * Floodgate only (e.g. behind Velocity/BungeeCord), both, or neither.
 */
object Bedrock {
    enum class Backend(val label: String) { GEYSER("Geyser"), FLOODGATE("Floodgate") }

    fun hasGeyser(): Boolean = Bukkit.getPluginManager().isPluginEnabled("Geyser-Spigot")
    fun hasFloodgate(): Boolean = Bukkit.getPluginManager().isPluginEnabled("floodgate")
    fun available(): Boolean = hasGeyser() || hasFloodgate()

    /** Which Bedrock bridge recognizes [player], or null for Java players (and when neither bridge is installed). */
    fun backendOf(player: Player): Backend? {
        val uuid = player.uniqueId
        if (hasGeyser() && runCatching { GeyserBridge.isBedrockPlayer(uuid) }.getOrDefault(false)) return Backend.GEYSER
        if (hasFloodgate() && runCatching { FloodgateBridge.isFloodgatePlayer(uuid) }.getOrDefault(false)) return Backend.FLOODGATE
        return null
    }

    fun isBedrock(player: Player): Boolean = backendOf(player) != null

    /** Closes any open Bedrock form for [player], if their bridge supports it. */
    fun closeForm(player: Player) {
        val uuid = player.uniqueId
        if (hasGeyser() && runCatching { GeyserBridge.closeForm(uuid) }.getOrDefault(false)) return
        if (hasFloodgate()) runCatching { FloodgateBridge.closeForm(uuid) }
    }

    /** Short status line for `/femmobs status`, e.g. "Geyser + Floodgate" or "none". */
    fun summary(): String = formatBackends(hasGeyser(), hasFloodgate())

    /** Human-readable client description for `/npc debug`, e.g. "Bedrock (Geyser, Android, Touch)" or "Java". */
    fun describe(player: Player): String {
        val backend = backendOf(player) ?: return "Java"
        val uuid = player.uniqueId
        val (device, input) = when (backend) {
            Backend.GEYSER -> runCatching { GeyserBridge.clientInfo(uuid) }.getOrNull() ?: (null to null)
            Backend.FLOODGATE -> runCatching { FloodgateBridge.clientInfo(uuid) }.getOrNull() ?: (null to null)
        }
        return formatClientDescription(backend, device, input)
    }
}

/** Isolated Geyser API bridge: only loaded when `Geyser-Spigot` is enabled. */
internal object GeyserBridge {
    fun isBedrockPlayer(uuid: UUID): Boolean = GeyserApi.api().isBedrockPlayer(uuid)

    fun sendForm(uuid: UUID, form: Form): Boolean = GeyserApi.api().sendForm(uuid, form)

    fun closeForm(uuid: UUID): Boolean {
        val connection = GeyserApi.api().connectionByUuid(uuid) ?: return false
        connection.closeForm()
        return true
    }

    fun clientInfo(uuid: UUID): Pair<String?, String?> {
        val connection = GeyserApi.api().connectionByUuid(uuid) ?: return null to null
        return connection.platform().toString() to connection.inputMode().toString()
    }
}

/** Isolated Floodgate API bridge: only loaded when `floodgate` is enabled. */
internal object FloodgateBridge {
    fun isFloodgatePlayer(uuid: UUID): Boolean = FloodgateApi.getInstance()?.isFloodgatePlayer(uuid) == true

    fun sendForm(uuid: UUID, form: Form): Boolean = FloodgateApi.getInstance()?.sendForm(uuid, form) == true

    fun closeForm(uuid: UUID): Boolean = FloodgateApi.getInstance()?.closeForm(uuid) == true

    fun clientInfo(uuid: UUID): Pair<String?, String?> {
        val player = FloodgateApi.getInstance()?.getPlayer(uuid) ?: return null to null
        return player.deviceOs?.toString() to player.inputMode?.toString()
    }
}

/** Validated slider bounds for Cumulus (which throws on non-positive steps, reversed bounds, or out-of-range defaults). */
data class SliderSpec(val min: Float, val max: Float, val step: Float, val initial: Float)

internal fun normalizeSlider(min: Float, max: Float, step: Float?, initial: Float?): SliderSpec {
    val safeMin = if (min.isFinite()) min else 0f
    val rawMax = if (max.isFinite()) max else safeMin + 10f
    val safeMax = if (rawMax > safeMin) rawMax else safeMin + 1f
    val span = safeMax - safeMin
    val rawStep = step?.takeIf { it.isFinite() && it > 0f } ?: 1f
    val safeStep = rawStep.coerceAtMost(span)
    val rawInitial = initial?.takeIf { it.isFinite() } ?: safeMin
    val clamped = rawInitial.coerceIn(safeMin, safeMax)
    return SliderSpec(safeMin, safeMax, safeStep, clamped)
}

internal fun formatSliderValue(value: Float): String =
    if (value % 1f == 0f) value.toInt().toString() else value.toString()

internal fun formatButtonLabel(label: String, subtext: String?): String {
    val extra = subtext?.trim().orEmpty()
    if (extra.isEmpty()) return label
    val styled = if (extra.startsWith('§')) extra else "§7$extra"
    return "$label\n$styled"
}

internal fun formatBackends(geyser: Boolean, floodgate: Boolean): String = when {
    geyser && floodgate -> "Geyser + Floodgate"
    geyser -> "Geyser"
    floodgate -> "Floodgate"
    else -> "none"
}

internal fun formatClientDescription(backend: Bedrock.Backend?, device: String?, inputMode: String?): String {
    if (backend == null) return "Java"
    fun clean(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("UNKNOWN", true) }
    val parts = listOfNotNull(backend.label, clean(device), clean(inputMode))
    return "Bedrock (${parts.joinToString(", ")})"
}

/**
 * Native Bedrock forms via Cumulus (supplied by either Geyser or Floodgate): used for NPC dialogs, the `/villager`
 * trader builder, and `/femmobs gui`. Only loaded when [Bedrock.isBedrock] is true.
 *
 * Result handlers run on Geyser/Floodgate's thread: callers that touch Bukkit entities, inventories, or worlds must
 * hop onto `player.scheduler.run(plugin, ...)` inside their callback.
 */
object BedrockForms {
    /** Bedrock forms understand § colors but not hex ones; legacySection() picks the nearest named color. */
    private val legacy = LegacyComponentSerializer.legacySection()

    fun text(component: Component): String = legacy.serialize(component)

    /** One answer button: its text, optional subtitle (e.g. tooltip), and action with any field values. */
    class Answer(val label: Component, val subtext: Component? = null, val pick: (Map<String, String>) -> Unit)

    /** One simple button for admin menus and builders. */
    class Button(val label: String, val subtext: String? = null, val click: () -> Unit)

    /** A field in a custom form, already resolved for this player. */
    sealed class Field(val key: String, val label: Component) {
        class Text(key: String, label: Component, val initial: String, val placeholder: String = "") : Field(key, label)
        class Select(key: String, label: Component, val options: List<Pair<String, Component>>, val initial: Int) : Field(key, label)
        class Toggle(key: String, label: Component, val initial: Boolean) : Field(key, label)
        class Slider(key: String, label: Component, val min: Float, val max: Float, val step: Float?, val initial: Float?) : Field(key, label)
    }

    /**
     * Shows a dialog as a Bedrock form. With fields, the player first fills them in (a custom form), then picks an
     * answer (a button form); without, it's just the button form. [closed] runs if the player dismisses the form
     * without picking an answer.
     */
    fun show(player: Player, title: Component, text: List<Component>, fields: List<Field>, answers: List<Answer>, closed: (() -> Unit)?) {
        val usableFields = fields.filter { it !is Field.Select || it.options.isNotEmpty() }
        if (usableFields.isEmpty()) {
            buttons(player, title, text, answers, emptyMap(), closed)
            return
        }
        custom(player, legacy.serialize(title), text.joinToString("\n") { legacy.serialize(it) }, usableFields, { values ->
            // Nothing to choose between: submitting is the answer.
            when (answers.size) {
                0 -> closed?.invoke()
                1 -> answers[0].pick(values)
                else -> buttons(player, title, emptyList(), answers, values, closed)
            }
        }, closed)
    }

    private fun buttons(player: Player, title: Component, text: List<Component>, answers: List<Answer>, values: Map<String, String>, closed: (() -> Unit)?) {
        val form = SimpleForm.builder()
            .title(legacy.serialize(title))
            .content(text.joinToString("\n") { legacy.serialize(it) })
        answers.forEach { a ->
            form.button(formatButtonLabel(legacy.serialize(a.label), a.subtext?.let(legacy::serialize)))
        }
        form.validResultHandler { response -> answers.getOrNull(response.clickedButtonId())?.pick?.invoke(values) }
        if (closed != null) form.closedOrInvalidResultHandler(Runnable { closed() })
        send(player, form.build())
    }

    /** Sends a [SimpleForm] with plain/§-colored text buttons. */
    fun simple(player: Player, title: String, content: String = "", buttons: List<Button>, closed: (() -> Unit)? = null) {
        val form = SimpleForm.builder().title(title).content(content)
        buttons.forEach { b -> form.button(formatButtonLabel(b.label, b.subtext)) }
        form.validResultHandler { response -> buttons.getOrNull(response.clickedButtonId())?.click?.invoke() }
        if (closed != null) form.closedOrInvalidResultHandler(Runnable { closed() })
        send(player, form.build())
    }

    /** Sends a [CustomForm] with optional top [content] label and [fields]; [onSubmit] receives key → string value. */
    fun custom(
        player: Player,
        title: String,
        content: String = "",
        fields: List<Field>,
        onSubmit: (Map<String, String>) -> Unit,
        closed: (() -> Unit)? = null,
    ) {
        val usable = fields.filter { it !is Field.Select || it.options.isNotEmpty() }
        val form = CustomForm.builder().title(title)
        val hasLabel = content.isNotBlank()
        if (hasLabel) form.label(content)
        usable.forEach { f ->
            val label = legacy.serialize(f.label)
            when (f) {
                is Field.Text -> form.input(label, f.placeholder, f.initial)
                is Field.Select -> form.dropdown(label, f.options.map { legacy.serialize(it.second) }, f.initial.coerceIn(0, f.options.lastIndex))
                is Field.Toggle -> form.toggle(label, f.initial)
                is Field.Slider -> {
                    val s = normalizeSlider(f.min, f.max, f.step, f.initial)
                    form.slider(label, s.min, s.max, s.step, s.initial)
                }
            }
        }
        // The label (if any) is component 0, so the fields' answers start after it.
        val offset = if (hasLabel) 1 else 0
        form.validResultHandler { response ->
            val values = usable.mapIndexed { i, f ->
                val at = i + offset
                f.key to when (f) {
                    is Field.Text -> response.asInput(at) ?: ""
                    is Field.Select -> f.options.getOrNull(response.asDropdown(at))?.first ?: ""
                    is Field.Toggle -> response.asToggle(at).toString()
                    is Field.Slider -> formatSliderValue(response.asSlider(at))
                }
            }.toMap()
            onSubmit(values)
        }
        if (closed != null) form.closedOrInvalidResultHandler(Runnable { closed() })
        send(player, form.build())
    }

    /** Sends a two-button [ModalForm] confirmation prompt. */
    fun modal(player: Player, title: String, content: String, yesLabel: String, noLabel: String, onYes: () -> Unit, onNo: (() -> Unit)? = null) {
        val form = ModalForm.builder()
            .title(title)
            .content(content)
            .button1(yesLabel)
            .button2(noLabel)
            .validResultHandler { response ->
                if (response.clickedFirst()) onYes() else onNo?.invoke()
            }
        if (onNo != null) form.closedOrInvalidResultHandler(Runnable { onNo() })
        send(player, form.build())
    }

    /** Sends [form] through Geyser (if running locally and aware of the player) or Floodgate (including proxy setups). */
    private fun send(player: Player, form: Form): Boolean {
        val uuid = player.uniqueId
        if (Bedrock.hasGeyser() && runCatching { GeyserBridge.sendForm(uuid, form) }.getOrDefault(false)) return true
        if (Bedrock.hasFloodgate() && runCatching { FloodgateBridge.sendForm(uuid, form) }.getOrDefault(false)) return true
        return false
    }
}
