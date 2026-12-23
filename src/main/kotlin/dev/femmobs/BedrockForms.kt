package dev.femmobs

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemFlag
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.geysermc.cumulus.form.CustomForm
import org.geysermc.cumulus.form.Form
import org.geysermc.cumulus.form.ModalForm
import org.geysermc.cumulus.form.SimpleForm
import org.geysermc.floodgate.api.FloodgateApi
import org.geysermc.geyser.api.GeyserApi
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a player is on Bedrock (via Geyser-Spigot or Floodgate). Kept apart from the bridge objects and
 * [BedrockForms], which import Geyser/Floodgate/Cumulus classes: this object only uses Bukkit types in its
 * signatures and checks plugin state before touching any optional bridge, so FemMobs runs fine with Geyser only,
 * Floodgate only (e.g. behind Velocity/BungeeCord), both, or neither.
 */
object Bedrock {
    enum class Backend(val label: String) { GEYSER("Geyser"), FLOODGATE("Floodgate") }

    @Volatile private var plugin: Plugin? = null
    private val warned = ConcurrentHashMap.newKeySet<String>()

    fun init(plugin: Plugin) { this.plugin = plugin }
    internal fun plugin(): Plugin? = plugin

    fun hasGeyser(): Boolean = Bukkit.getPluginManager().isPluginEnabled("Geyser-Spigot")
    fun hasFloodgate(): Boolean = Bukkit.getPluginManager().isPluginEnabled("floodgate")
    fun available(): Boolean = hasGeyser() || hasFloodgate()

    /**
     * One line for the log after start-up, so admins can see whether Bedrock players get forms. It actually calls
     * each installed bridge, so a hook that can't work shows up here instead of failing quietly later.
     */
    fun status(): String {
        if (!available()) return "Geyser and Floodgate aren't installed: Bedrock players get the normal dialogs."
        val working = ArrayList<String>()
        val broken = ArrayList<String>()
        fun check(name: String, installed: Boolean, version: String?, probe: () -> Unit) {
            if (!installed) return
            try { probe(); working += "$name $version" } catch (e: Throwable) { broken += "$name $version ($e)" }
        }
        val pm = Bukkit.getPluginManager()
        check("Geyser", hasGeyser(), pm.getPlugin("Geyser-Spigot")?.pluginMeta?.version) { GeyserBridge.isBedrockPlayer(UUID(0, 0)) }
        check("Floodgate", hasFloodgate(), pm.getPlugin("floodgate")?.pluginMeta?.version) { FloodgateBridge.isFloodgatePlayer(UUID(0, 0)) }
        return when {
            broken.isEmpty() -> "Bedrock forms are on (${working.joinToString(", ")})."
            working.isEmpty() -> "Bedrock support is installed but FemMobs couldn't use it: ${broken.joinToString("; ")}. Bedrock players get dialogs as chest menus."
            else -> "Bedrock forms are on (${working.joinToString(", ")}); couldn't use ${broken.joinToString("; ")}."
        }
    }

    /** Which Bedrock bridge recognizes [player], or null for Java players (and when neither bridge is installed). */
    fun backendOf(player: Player): Backend? {
        val uuid = player.uniqueId
        var failed = false
        if (hasGeyser()) {
            try { if (GeyserBridge.isBedrockPlayer(uuid)) return Backend.GEYSER } catch (e: Throwable) {
                failed = true
                warn("geyser-check", "Geyser couldn't say whether ${player.name} is on Bedrock", e)
            }
        }
        if (hasFloodgate()) {
            try { if (FloodgateBridge.isFloodgatePlayer(uuid)) return Backend.FLOODGATE } catch (e: Throwable) {
                failed = true
                warn("floodgate-check", "Floodgate couldn't say whether ${player.name} is on Bedrock", e)
            }
        }
        // If a bridge is broken, a Floodgate UUID (one that starts with zeros, which unlinked Bedrock players get)
        // still counts, so they get forms or chest menus instead of chat they can't click.
        if (failed && uuid.mostSignificantBits == 0L) return Backend.FLOODGATE
        return null
    }

    /** Logs [message] once per [key], so a broken bridge doesn't flood the log but never fails silently. */
    internal fun warn(key: String, message: String, e: Throwable?) {
        if (!warned.add(key)) return
        val logger = plugin?.logger ?: return
        logger.warning(if (e == null) message else "$message: $e")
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

    /** Human-readable client description for `/npc debug`, e.g. "Bedrock (Geyser, Android, Touch)" or "Java (1.21.4 / protocol 769)". */
    fun describe(player: Player): String {
        val backend = backendOf(player) ?: return ViaSupport.describeJava(player)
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

    /**
     * Whether FemMobs can build Bedrock forms at all (it reaches Geyser/Floodgate's Cumulus classes). Checked once;
     * the admin menus use it to fall back to their chest menus instead of failing when it can't.
     */
    fun usable(): Boolean = usable
    private val usable: Boolean by lazy {
        try { SimpleForm.builder(); true } catch (e: Throwable) {
            Bedrock.warn("cumulus", "Couldn't use Bedrock forms (Cumulus classes); Bedrock players get chest menus instead", e)
            false
        }
    }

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
        val sent = attempt(player, "custom") {
            custom(player, legacy.serialize(title), text.joinToString("\n") { legacy.serialize(it) }, usableFields, { values ->
                // Nothing to choose between: submitting is the answer.
                when (answers.size) {
                    0 -> closed?.invoke()
                    1 -> answers[0].pick(values)
                    else -> buttons(player, title, emptyList(), answers, values, closed)
                }
            }, closed)
        }
        // No form: a chest menu can't hold fields, so they keep their starting values.
        if (!sent) chest(player, title, text, answers, usableFields.associate { it.key to it.initialValue() })
    }

    private fun Field.initialValue(): String = when (this) {
        is Field.Text -> initial
        is Field.Select -> options.getOrNull(initial)?.first ?: ""
        is Field.Toggle -> initial.toString()
        is Field.Slider -> formatSliderValue(normalizeSlider(min, max, step, initial).initial)
    }

    private fun buttons(player: Player, title: Component, text: List<Component>, answers: List<Answer>, values: Map<String, String>, closed: (() -> Unit)?) {
        if (!attempt(player, "simple") { buttonForm(player, title, text, answers, values, closed) }) chest(player, title, text, answers, values)
    }

    /**
     * Runs [send], which builds and sends a form; false if it couldn't. Building touches Geyser/Floodgate's Cumulus
     * classes, so if FemMobs can't reach them this throws (NoClassDefFoundError) before anything is sent: catch that
     * too, so the player still gets the chest menu and the log says why, once.
     */
    private fun attempt(player: Player, kind: String, send: () -> Boolean): Boolean = try { send() } catch (e: Throwable) {
        Bedrock.warn("build-$kind", "Couldn't build a Bedrock form for ${player.name}; they get a chest menu instead", e)
        false
    }

    private fun buttonForm(player: Player, title: Component, text: List<Component>, answers: List<Answer>, values: Map<String, String>, closed: (() -> Unit)?): Boolean {
        val form = SimpleForm.builder()
            .title(legacy.serialize(title))
            .content(text.joinToString("\n") { legacy.serialize(it) })
        answers.forEach { a ->
            form.button(formatButtonLabel(legacy.serialize(a.label), a.subtext?.let(legacy::serialize)))
        }
        form.validResultHandler { response -> answers.getOrNull(response.clickedButtonId())?.pick?.invoke(values) }
        if (closed != null) form.closedOrInvalidResultHandler(Runnable { closed() })
        return send(player, form.build())
    }

    /**
     * When no form can be sent: a chest menu, which Bedrock players can tap. The lines are on a book in the middle
     * of the top row (tap it to read them), and each answer is a slot below.
     */
    private fun chest(player: Player, title: Component, text: List<Component>, answers: List<Answer>, values: Map<String, String>) {
        val plugin = Bedrock.plugin() ?: return
        val rows = (1 + (answers.size + 8) / 9).coerceIn(2, 6)
        val menu = Menu(rows, PlainTextComponentSerializer.plainText().serialize(title).ifBlank { Texts.plain("dialogs.chest-title") }.take(32))
        val lines = text.ifEmpty { listOf(Texts.parse("dialogs.chest-no-text")) }
        menu.set(4, item(Material.WRITABLE_BOOK, lines.first(), lines.drop(1)))
        answers.take((rows - 1) * 9).forEachIndexed { i, answer ->
            menu.set(9 + i, item(Material.PAPER, answer.label, listOfNotNull(answer.subtext))) { p, _ ->
                p.closeInventory()
                answer.pick(values)
            }
        }
        player.scheduler.run(plugin, { menu.open(player) }, null)
    }

    private fun item(material: Material, name: Component, lore: List<Component>): ItemStack = ItemStack(material).also { item ->
        item.editMeta { meta ->
            meta.displayName(name.colorIfAbsent(NamedTextColor.WHITE).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE))
            if (lore.isNotEmpty()) meta.lore(lore.map { it.colorIfAbsent(NamedTextColor.GRAY).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE) })
            meta.addItemFlags(*ItemFlag.entries.toTypedArray())
        }
    }

    /** Sends a [SimpleForm] with plain/§-colored text buttons. Returns true if dispatched. */
    fun simple(player: Player, title: String, content: String = "", buttons: List<Button>, closed: (() -> Unit)? = null): Boolean =
        attempt(player, "simple") {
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
    ): Boolean {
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
        return send(player, form.build())
    }

    /** Sends a two-button [ModalForm] confirmation prompt. Returns true if dispatched. */
    fun modal(player: Player, title: String, content: String, yesLabel: String, noLabel: String, onYes: () -> Unit, onNo: (() -> Unit)? = null): Boolean =
        attempt(player, "modal") {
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
        if (Bedrock.hasGeyser()) {
            try { if (GeyserBridge.sendForm(uuid, form)) return true } catch (e: Throwable) {
                Bedrock.warn("geyser-send", "Geyser couldn't send a Bedrock form to ${player.name}", e)
            }
        }
        if (Bedrock.hasFloodgate()) {
            try { if (FloodgateBridge.sendForm(uuid, form)) return true } catch (e: Throwable) {
                Bedrock.warn("floodgate-send", "Floodgate couldn't send a Bedrock form to ${player.name}", e)
            }
        }
        Bedrock.warn("not-sent", "No Bedrock form could be sent to ${player.name}", null)
        return false
    }
}
