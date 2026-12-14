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
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

/**
 * Dialogs for Bedrock players (Geyser + Floodgate). Bedrock can't click chat answers or use Java dialog windows, so
 * a dialog with answers is sent as a Bedrock form: the NPC's lines at the top, one button per answer. If a form
 * can't be sent, the player gets a chest menu instead (the lines on a book, one slot per answer).
 *
 * Floodgate is reached through its own class loader by reflection, so FemMobs never depends on sharing a classpath
 * with it and runs fine without it. Anything that goes wrong is logged once instead of silently falling back to chat.
 */
object Bedrock {
    /** Bedrock forms understand § colors but not hex ones; legacySection() picks the nearest named color. */
    private val legacy = LegacyComponentSerializer.legacySection()
    private val plain = PlainTextComponentSerializer.plainText()

    @Volatile private var plugin: Plugin? = null
    /** The Floodgate plugin instance [api] was made for; a reloaded Floodgate gets a new hook. */
    @Volatile private var hookedTo: Plugin? = null
    @Volatile private var api: Floodgate? = null
    @Volatile private var hookError: String? = null
    private val warned = ConcurrentHashMap.newKeySet<String>()

    fun init(plugin: Plugin) { this.plugin = plugin }

    /** One line for the log after start-up, so admins can see whether Bedrock players get forms. */
    fun status(): String {
        val fg = floodgatePlugin() ?: return "Floodgate isn't installed: Bedrock players get the normal dialogs."
        val version = fg.pluginMeta.version
        return if (floodgate() != null) "Bedrock forms are on (Floodgate $version)."
        else "Floodgate $version is installed but FemMobs couldn't use it (${hookError ?: "unknown error"}): Bedrock players get dialogs as chest menus."
    }

    private fun floodgatePlugin(): Plugin? = Bukkit.getPluginManager().getPlugin("floodgate")?.takeIf { it.isEnabled }

    private fun floodgate(): Floodgate? {
        val fg = floodgatePlugin() ?: return null
        if (hookedTo === fg) return api
        synchronized(this) {
            if (hookedTo !== fg) {
                api = try { Floodgate(fg.javaClass.classLoader) } catch (e: Throwable) {
                    hookError = cause(e).toString()
                    warn("hook", "Couldn't hook into Floodgate, Bedrock players get dialogs as chest menus", e)
                    null
                }
                hookedTo = fg
            }
            return api
        }
    }

    /**
     * Whether [player] is on Bedrock. Asks Floodgate; if FemMobs can't reach its API, a Floodgate UUID (one that starts
     * with zeros, which unlinked Bedrock players get) still counts, so they get chest menus instead of chat.
     */
    fun isBedrock(player: Player): Boolean {
        if (floodgatePlugin() == null) return false
        val api = floodgate() ?: return player.uniqueId.mostSignificantBits == 0L
        return try { api.isPlayer(player.uniqueId) } catch (e: Throwable) {
            warn("check", "Floodgate couldn't say whether ${player.name} is on Bedrock", e)
            player.uniqueId.mostSignificantBits == 0L
        }
    }

    /** One answer: its text, and what happens when it's picked (with the fields' values, if the dialog has any). */
    class Answer(val label: Component, val pick: (Map<String, String>) -> Unit)

    /** A field of the dialog, already resolved for this player. */
    sealed class Field(val key: String, val label: Component) {
        class Text(key: String, label: Component, val initial: String) : Field(key, label)
        class Select(key: String, label: Component, val options: List<Pair<String, Component>>, val initial: Int) : Field(key, label)
        class Toggle(key: String, label: Component, val initial: Boolean) : Field(key, label)
        class Slider(key: String, label: Component, val min: Float, val max: Float, val step: Float, val initial: Float) : Field(key, label)

        /** The value a chest menu uses, since it has no fields to fill in. */
        fun initialValue(): String = when (this) {
            is Text -> initial
            is Select -> options.getOrNull(initial)?.first ?: ""
            is Toggle -> initial.toString()
            is Slider -> number(initial)
        }
    }

    /**
     * Shows the dialog as a form. With fields, the player first fills them in (a custom form), then picks an answer
     * (a button form); without, it's just the button form. [closed] runs when they close it without picking.
     */
    fun show(player: Player, title: Component, text: List<Component>, fields: List<Field>, answers: List<Answer>, closed: (() -> Unit)?) {
        if (fields.isEmpty()) { buttons(player, title, text, answers, emptyMap(), closed); return }
        val api = floodgate()
        val sent = api != null && send(player, "custom") {
            api.custom(
                title = legacy.serialize(title),
                label = if (text.isNotEmpty()) text.joinToString("\n") { legacy.serialize(it) } else null,
                fields = fields.map { f ->
                    val label = legacy.serialize(f.label)
                    when (f) {
                        is Field.Text -> Floodgate.Input.Text(label, f.initial)
                        is Field.Select -> Floodgate.Input.Dropdown(label, f.options.map { legacy.serialize(it.second) },
                            f.initial.coerceIn(0, (f.options.size - 1).coerceAtLeast(0)))
                        is Field.Toggle -> Floodgate.Input.Toggle(label, f.initial)
                        is Field.Slider -> Floodgate.Input.Slider(label, f.min, f.max, f.step, f.initial.coerceIn(f.min, f.max))
                    }
                },
                player = player.uniqueId,
                answered = { raw -> onPlayer(player) { afterFields(player, title, answers, fieldValues(fields, raw), closed) } },
                closed = { onPlayer(player) { closed?.invoke() } },
            )
        }
        // No form: a chest menu can't hold fields, so they keep their starting values.
        if (!sent) chest(player, title, text, answers, fields.associate { it.key to it.initialValue() })
    }

    private fun afterFields(player: Player, title: Component, answers: List<Answer>, values: Map<String, String>, closed: (() -> Unit)?) {
        // Nothing to choose between: submitting is the answer.
        when (answers.size) {
            0 -> closed?.invoke()
            1 -> answers[0].pick(values)
            else -> buttons(player, title, emptyList(), answers, values, closed)
        }
    }

    private fun fieldValues(fields: List<Field>, raw: List<Any?>): Map<String, String> = fields.mapIndexed { i, f ->
        val v = raw.getOrNull(i)
        f.key to when (f) {
            is Field.Text -> v as? String ?: ""
            is Field.Select -> f.options.getOrNull(v as? Int ?: -1)?.first ?: ""
            is Field.Toggle -> (v as? Boolean ?: false).toString()
            is Field.Slider -> number(v as? Float ?: f.initial)
        }
    }.toMap()

    private fun number(value: Float): String = if (value % 1f == 0f) value.toInt().toString() else value.toString()

    /** The prompt at the top, one button per answer. */
    private fun buttons(player: Player, title: Component, text: List<Component>, answers: List<Answer>, values: Map<String, String>, closed: (() -> Unit)?) {
        val api = floodgate()
        val sent = api != null && send(player, "simple") {
            api.simple(
                title = legacy.serialize(title),
                content = text.joinToString("\n") { legacy.serialize(it) },
                buttons = answers.map { legacy.serialize(it.label) },
                player = player.uniqueId,
                clicked = { id -> onPlayer(player) { answers.getOrNull(id)?.pick?.invoke(values) } },
                closed = { onPlayer(player) { closed?.invoke() } },
            )
        }
        if (!sent) chest(player, title, text, answers, values)
    }

    /** Sends a form; false (and a warning, once) if Floodgate refused or failed. */
    private fun send(player: Player, kind: String, send: () -> Boolean): Boolean = try {
        send().also { if (!it) warn("refused-$kind", "Floodgate didn't send a Bedrock form to ${player.name}; they get a chest menu instead", null) }
    } catch (e: Throwable) {
        warn("send-$kind", "Couldn't send a Bedrock form to ${player.name}; they get a chest menu instead", e)
        false
    }

    /** Form answers arrive on Floodgate's thread; dialogs run on the player's own thread (Folia). */
    private fun onPlayer(player: Player, task: () -> Unit) {
        val plugin = plugin ?: return
        player.scheduler.run(plugin, { task() }, null)
    }

    /**
     * When no form can be sent: a chest menu, which Bedrock players can tap. The NPC's lines are on a book in the
     * middle of the top row (tap it to read them), and each answer is a slot below.
     */
    private fun chest(player: Player, title: Component, text: List<Component>, answers: List<Answer>, values: Map<String, String>) {
        val plugin = plugin ?: return
        val rows = (1 + (answers.size + 8) / 9).coerceIn(2, 6)
        val menu = Menu(rows, plain.serialize(title).ifBlank { "Dialog" }.take(32))
        val lines = text.ifEmpty { listOf(Component.text("...", NamedTextColor.GRAY)) }
        menu.set(4, item(Material.WRITABLE_BOOK, lines.first(), lines.drop(1)))
        answers.take((rows - 1) * 9).forEachIndexed { i, answer ->
            menu.set(9 + i, item(Material.PAPER, answer.label, emptyList())) { p, _ ->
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

    private fun cause(e: Throwable): Throwable = if (e is InvocationTargetException && e.cause != null) e.cause!! else e

    private fun warn(key: String, message: String, e: Throwable?) {
        if (!warned.add(key)) return
        val logger = plugin?.logger ?: return
        logger.warning(if (e == null) message else "$message: ${cause(e)}")
    }
}

/**
 * Floodgate's API (Cumulus forms), looked up in Floodgate's own class loader. Only the handful of methods FemMobs
 * uses; every name and signature here matches Floodgate 2.2 / Cumulus 1.1.
 */
private class Floodgate(private val loader: ClassLoader) {
    sealed class Input(val label: String) {
        class Text(label: String, val initial: String) : Input(label)
        class Dropdown(label: String, val options: List<String>, val initial: Int) : Input(label)
        class Toggle(label: String, val initial: Boolean) : Input(label)
        class Slider(label: String, val min: Float, val max: Float, val step: Float, val initial: Float) : Input(label)
    }

    private fun type(name: String): Class<*> = Class.forName(name, true, loader)
    private val float = java.lang.Float.TYPE
    private val int = Integer.TYPE
    private val bool = java.lang.Boolean.TYPE
    private val string = String::class.java

    private val apiType = type("org.geysermc.floodgate.api.FloodgateApi")
    private val instance: Any = apiType.getMethod("getInstance").invoke(null) ?: error("FloodgateApi.getInstance() is null")
    private val isFloodgatePlayer = apiType.getMethod("isFloodgatePlayer", UUID::class.java)
    private val sendForm = apiType.getMethod("sendForm", UUID::class.java, type("org.geysermc.cumulus.form.Form"))

    private val builder = type("org.geysermc.cumulus.form.util.FormBuilder")
    private val title = builder.getMethod("title", string)
    private val validHandler = builder.getMethod("validResultHandler", Consumer::class.java)
    private val closedHandler = builder.getMethod("closedOrInvalidResultHandler", Runnable::class.java)
    private val build = builder.getMethod("build")

    private val simpleBuilder = type("org.geysermc.cumulus.form.SimpleForm").getMethod("builder")
    private val simpleType = type("org.geysermc.cumulus.form.SimpleForm\$Builder")
    private val content = simpleType.getMethod("content", string)
    private val button = simpleType.getMethod("button", string)
    private val clickedButtonId = type("org.geysermc.cumulus.response.SimpleFormResponse").getMethod("clickedButtonId")

    private val customBuilder = type("org.geysermc.cumulus.form.CustomForm").getMethod("builder")
    private val customType = type("org.geysermc.cumulus.form.CustomForm\$Builder")
    private val label = customType.getMethod("label", string)
    private val input = customType.getMethod("input", string, string, string)
    private val dropdown = customType.getMethod("dropdown", string, List::class.java, int)
    private val toggle = customType.getMethod("toggle", string, bool)
    private val slider = customType.getMethod("slider", string, float, float, float, float)
    private val customResponse = type("org.geysermc.cumulus.response.CustomFormResponse")
    private val asInput = customResponse.getMethod("asInput", int)
    private val asDropdown = customResponse.getMethod("asDropdown", int)
    private val asToggle = customResponse.getMethod("asToggle", int)
    private val asSlider = customResponse.getMethod("asSlider", int)

    fun isPlayer(id: UUID): Boolean = isFloodgatePlayer.invoke(instance, id) as Boolean

    /** Calls a builder method; builders return themselves, so the result is ignored. */
    private fun Method.on(target: Any, vararg args: Any?) { invoke(target, *args) }

    private fun newBuilder(factory: Method): Any = factory.invoke(null) ?: error("${factory.declaringClass.simpleName}.builder() returned null")

    private fun finish(form: Any, player: UUID, valid: (Any) -> Unit, closed: () -> Unit): Boolean {
        validHandler.on(form, Consumer<Any> { valid(it) })
        closedHandler.on(form, Runnable { closed() })
        val built = build.invoke(form) ?: error("build() returned null")
        return sendForm.invoke(instance, player, built) as Boolean
    }

    fun simple(title: String, content: String, buttons: List<String>, player: UUID, clicked: (Int) -> Unit, closed: () -> Unit): Boolean {
        val form = newBuilder(simpleBuilder)
        this.title.on(form, title)
        this.content.on(form, content)
        buttons.forEach { button.on(form, it) }
        return finish(form, player, { clicked(clickedButtonId.invoke(it) as Int) }, closed)
    }

    /** [answered] gets each field's value in order (String, Int, Boolean or Float). The label, if any, comes first. */
    fun custom(title: String, label: String?, fields: List<Input>, player: UUID, answered: (List<Any?>) -> Unit, closed: () -> Unit): Boolean {
        val form = newBuilder(customBuilder)
        this.title.on(form, title)
        if (label != null) this.label.on(form, label)
        fields.forEach { f ->
            when (f) {
                is Input.Text -> input.on(form, f.label, "", f.initial)
                is Input.Dropdown -> dropdown.on(form, f.label, f.options, f.initial)
                is Input.Toggle -> toggle.on(form, f.label, f.initial)
                is Input.Slider -> slider.on(form, f.label, f.min, f.max, f.step, f.initial)
            }
        }
        val offset = if (label != null) 1 else 0
        return finish(form, player, { response ->
            answered(fields.mapIndexed { i, f ->
                val at = i + offset
                when (f) {
                    is Input.Text -> asInput.invoke(response, at)
                    is Input.Dropdown -> asDropdown.invoke(response, at)
                    is Input.Toggle -> asToggle.invoke(response, at)
                    is Input.Slider -> asSlider.invoke(response, at)
                }
            })
        }, closed)
    }
}
