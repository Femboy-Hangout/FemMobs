package dev.femmobs

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.command.CommandSender
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import java.io.File
import java.util.logging.Level

/**
 * Dialogs made and changed with commands (`/dialog create`, `line`, `button`, ...). They all live in one file,
 * `dialogs/made-in-game.yml`, so hand-written files (and their comments) are never rewritten; a dialog from another
 * file can be read and tried but not changed here. After each change the dialogs are read again (only the dialogs,
 * so running events aren't stopped) and a player sees the dialog's editor with clickable buttons.
 */
class DialogBuilder(private val feature: DialogFeature, private val plugin: FemMobsPlugin) {
    private val file get() = File(feature.folder, FILE)
    private val lock = Any()

    // ---------------------------------------------------------------- commands

    private val editableSuggestions = SuggestionProvider<CommandSourceStack> { _, b ->
        feature.ids().filter { feature.spec(it)?.file == FILE && it.startsWith(b.remainingLowerCase) }.forEach(b::suggest); b.buildFuture()
    }
    private fun CommandContext<CommandSourceStack>.str(name: String) = StringArgumentType.getString(this, name)
    private fun CommandContext<CommandSourceStack>.num(name: String) = IntegerArgumentType.getInteger(this, name)
    private val CommandContext<CommandSourceStack>.sender: CommandSender get() = source.sender

    /** Adds create, edit, delete, title, style, line, button and then to `/dialog`. */
    fun addTo(root: LiteralArgumentBuilder<CommandSourceStack>): LiteralArgumentBuilder<CommandSourceStack> {
        fun id() = Commands.argument("id", StringArgumentType.word()).suggests(editableSuggestions)
        fun n() = Commands.argument("n", IntegerArgumentType.integer(1))
        return root
            .then(Commands.literal("create").then(Commands.argument("id", StringArgumentType.word())
                .executes { ctx -> create(ctx.sender, ctx.str("id"), null) }
                .then(Commands.argument("npc", StringArgumentType.word()).executes { ctx -> create(ctx.sender, ctx.str("id"), ctx.str("npc")) })))
            .then(Commands.literal("edit").then(Commands.argument("id", StringArgumentType.word())
                .suggests { _, b -> feature.ids().filter { it.startsWith(b.remainingLowerCase) }.forEach(b::suggest); b.buildFuture() }
                .executes { ctx -> show(ctx.sender, ctx.str("id")) }))
            .then(Commands.literal("delete").then(id().executes { ctx -> delete(ctx.sender, ctx.str("id")) }))
            .then(Commands.literal("title").then(id().then(Commands.argument("text", StringArgumentType.greedyString())
                .executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> s.set("title", ctx.str("text").takeUnless(::isNone)); null } })))
            .then(Commands.literal("style").then(id().then(Commands.argument("style", StringArgumentType.word())
                .suggests { _, b -> listOf("chat", "window", "default").filter { it.startsWith(b.remainingLowerCase) }.forEach(b::suggest); b.buildFuture() }
                .executes { ctx ->
                    change(ctx.sender, ctx.str("id")) { s ->
                        when (val v = ctx.str("style").lowercase()) {
                            "chat", "window" -> { s.set("style", v); null }
                            "default", "none" -> { s.set("style", null); null }
                            else -> t("admin.dialogs.build.bad-style")
                        }
                    }
                })))
            .then(Commands.literal("line").then(id()
                .then(Commands.literal("add").then(Commands.argument("text", StringArgumentType.greedyString())
                    .executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> lines(s).also { it += ctx.str("text") }.let { s.set("text", it) }; null } }))
                .then(Commands.literal("set").then(n().then(Commands.argument("text", StringArgumentType.greedyString())
                    .executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> editAt(s, "text", ctx.num("n")) { list, i -> list[i] = withText(list[i], ctx.str("text")) } } })))
                .then(Commands.literal("remove").then(n().executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> editAt(s, "text", ctx.num("n")) { list, i -> list.removeAt(i) } } }))
                .then(Commands.literal("up").then(n().executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> editAt(s, "text", ctx.num("n")) { list, i -> move(list, i, -1) } } }))
                .then(Commands.literal("down").then(n().executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> editAt(s, "text", ctx.num("n")) { list, i -> move(list, i, 1) } } }))))
            .then(Commands.literal("button").then(id()
                .then(Commands.literal("add").then(Commands.argument("button", StringArgumentType.greedyString())
                    .executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> addButton(s, ctx.str("button")) } }))
                .then(Commands.literal("remove").then(n().executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> editAt(s, "buttons", ctx.num("n")) { list, i -> list.removeAt(i) } } }))
                .then(Commands.literal("up").then(n().executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> editAt(s, "buttons", ctx.num("n")) { list, i -> move(list, i, -1) } } }))
                .then(Commands.literal("down").then(n().executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> editAt(s, "buttons", ctx.num("n")) { list, i -> move(list, i, 1) } } }))))
            .then(Commands.literal("then").then(id().then(Commands.argument("action", StringArgumentType.greedyString())
                .suggests { _, b -> listOf("quest", "none").filter { it.startsWith(b.remainingLowerCase) }.forEach(b::suggest); b.buildFuture() }
                .executes { ctx -> change(ctx.sender, ctx.str("id")) { s -> s.set("then", ctx.str("action").takeUnless(::isNone)?.let { listOf(it) }); null } })))
    }

    // ---------------------------------------------------------------- changes

    private fun create(sender: CommandSender, rawId: String, npc: String?): Int {
        val id = rawId.lowercase()
        if (!ID.matches(id)) { sender.reply("admin.dialogs.build.bad-id"); return 0 }
        if (feature.has(id)) {
            val other = feature.spec(id)!!.file
            sender.reply("admin.dialogs.build.exists", "dialog" to id, "file" to other)
            if (other == FILE) show(sender, id)
            return 0
        }
        val ok = write(sender) { yaml ->
            val s = yaml.createSection(id)
            s.set("text", listOf(t("admin.dialogs.build.first-line")))
            s.set("buttons", listOf(linkedMapOf("label" to t("admin.dialogs.build.goodbye"), "actions" to listOf("close"))))
        }
        if (!ok) return 0
        sender.reply("admin.dialogs.build.created", "dialog" to id, "file" to "dialogs/$FILE")
        npc?.let { feature.onCreatedForNpc?.invoke(sender, it, id) }
        show(sender, id)
        return 1
    }

    private fun delete(sender: CommandSender, id: String): Int {
        if (!editable(sender, id)) return 0
        if (!write(sender) { it.set(id, null) }) return 0
        sender.reply("admin.dialogs.build.deleted", "dialog" to id)
        return 1
    }

    /** Applies [edit] to dialog [id]'s section and saves; [edit] returns a problem to show instead, or null. */
    private fun change(sender: CommandSender, id: String, edit: (ConfigurationSection) -> String?): Int {
        if (!editable(sender, id)) return 0
        var problem: String? = null
        val ok = write(sender) { yaml ->
            val s = yaml.getConfigurationSection(id) ?: yaml.createSection(id)
            problem = edit(s)
        }
        if (!ok) return 0
        problem?.let { sender.sendMessage(Msg.line(it, Msg.Tone.ERROR)); return 0 }
        if (sender is Player && !Bedrock.isBedrock(sender)) show(sender, id) else sender.reply("admin.dialogs.build.saved", "dialog" to id)
        return 1
    }

    private fun editable(sender: CommandSender, id: String): Boolean {
        val spec = feature.spec(id) ?: run { sender.reply("admin.dialogs.unknown", "dialog" to id); return false }
        if (spec.file != FILE) { sender.reply("admin.dialogs.build.not-editable", "dialog" to id, "file" to spec.file, "made" to FILE); return false }
        return true
    }

    /** Reads made-in-game.yml, lets [edit] change it, writes it and reads the dialogs again. */
    private fun write(sender: CommandSender, edit: (YamlConfiguration) -> Unit): Boolean = synchronized(lock) {
        try {
            val yaml = if (file.exists()) YamlConfiguration.loadConfiguration(file) else YamlConfiguration()
            yaml.options().setHeader(HEADER)
            edit(yaml)
            file.parentFile.mkdirs()
            yaml.save(file)
            feature.reloadDialogs()
            true
        } catch (failure: Exception) {
            plugin.logger.log(Level.WARNING, "Could not save dialogs/$FILE", failure)
            sender.reply("admin.config-save-failed", "error" to (failure.message ?: failure.javaClass.simpleName))
            false
        }
    }

    /** `text:` as a list (one line may be written as a plain string). Lines with `if:` stay maps. */
    private fun lines(s: ConfigurationSection): MutableList<Any?> =
        if (s.isList("text")) s.getList("text")!!.toMutableList() else listOfNotNull(s.getString("text")).toMutableList()

    private fun editAt(s: ConfigurationSection, key: String, n: Int, edit: (MutableList<Any?>, Int) -> Unit): String? {
        val list = if (key == "text") lines(s) else s.getMapList(key).map { LinkedHashMap(it) as Any? }.toMutableList()
        if (n !in 1..list.size) return t("admin.dialogs.build.no-such", "n" to n, "count" to list.size)
        edit(list, n - 1)
        s.set(key, list)
        return null
    }

    private fun withText(old: Any?, text: String): Any? = if (old is Map<*, *>) LinkedHashMap(old).also { it["text"] = text } else text

    private fun move(list: MutableList<Any?>, i: Int, by: Int) {
        val to = (i + by).coerceIn(0, list.lastIndex)
        if (to != i) list.add(to, list.removeAt(i))
    }

    /** "Label | action | action"; with no action the button just closes. */
    private fun addButton(s: ConfigurationSection, input: String): String? {
        val parts = input.split('|').map { it.trim() }
        val label = parts.first().ifEmpty { return t("admin.dialogs.build.button-format") }
        val actions = parts.drop(1).filter { it.isNotEmpty() }.ifEmpty { listOf("close") }
        val list = s.getMapList("buttons").map { LinkedHashMap(it) as Map<*, *> }.toMutableList()
        list += linkedMapOf("label" to label, "actions" to actions)
        s.set("buttons", list)
        return null
    }

    private fun isNone(value: String) = value.trim().lowercase() in setOf("none", "-", "")

    // ---------------------------------------------------------------- the editor

    fun show(sender: CommandSender, id: String): Int {
        val spec = feature.spec(id) ?: run { sender.reply("admin.dialogs.unknown", "dialog" to id); return 0 }
        if (sender !is Player || Bedrock.isBedrock(sender)) { sender.reply("admin.dialogs.build.java-only", "dialog" to id); return 1 }
        if (spec.file != FILE) { sender.reply("admin.dialogs.build.not-editable", "dialog" to id, "file" to spec.file, "made" to FILE); return 0 }
        val raw = synchronized(lock) { YamlConfiguration.loadConfiguration(file).getConfigurationSection(id) }
        val lines = mutableListOf<Component>()
        lines += Component.empty()
        lines += Component.text(t("admin.dialogs.build.header", "dialog" to id), Msg.PINK_COLOR).decorate(TextDecoration.BOLD)
        lines += join(label(t("admin.dialogs.build.title")), Component.text(spec.title ?: t("admin.dialogs.build.title-npc"), NamedTextColor.AQUA),
            button(t("admin.npcs.menu.change"), "/dialog title $id ${spec.title ?: ""}", t("admin.dialogs.build.title-hover"), suggest = true),
            button(t("admin.traders.clear"), "/dialog title $id none", t("admin.dialogs.build.title-clear-hover")))
        lines += join(label(t("admin.dialogs.build.style")),
            option(t("admin.dialogs.build.style-chat"), spec.style == DialogStyle.CHAT, "/dialog style $id chat", t("admin.dialogs.build.style-chat-hover")),
            option(t("admin.dialogs.build.style-window"), spec.style == DialogStyle.WINDOW, "/dialog style $id window", t("admin.dialogs.build.style-window-hover")),
            option(t("admin.dialogs.build.style-default"), spec.style == null, "/dialog style $id default", t("admin.dialogs.build.style-default-hover")))
        lines += label(t("admin.dialogs.build.lines"))
        val rawLines = raw?.let(::lines) ?: mutableListOf()
        if (rawLines.isEmpty()) lines += Component.text("  " + t("admin.dialogs.build.no-lines"), Msg.MUTED_COLOR)
        rawLines.forEachIndexed { i, line ->
            val n = i + 1
            val text = (line as? Map<*, *>)?.get("text")?.toString() ?: line?.toString() ?: ""
            lines += join(Component.text("  $n.", Msg.PINK_COLOR), MiniText.parse(text),
                button("✎", "/dialog line $id set $n $text", t("admin.dialogs.build.line-edit-hover"), suggest = true),
                button("↑", "/dialog line $id up $n", t("admin.bedrock.move-up")),
                button("↓", "/dialog line $id down $n", t("admin.bedrock.move-down")),
                button("✖", "/dialog line $id remove $n", t("admin.dialogs.build.line-remove-hover"), Msg.ERROR_COLOR))
        }
        lines += button(t("admin.dialogs.build.line-add"), "/dialog line $id add ", t("admin.dialogs.build.line-add-hover"), Msg.SUCCESS_COLOR, suggest = true)
        lines += label(t("admin.dialogs.build.buttons"))
        if (spec.buttons.isEmpty()) lines += Component.text("  " + t("admin.dialogs.build.no-buttons"), Msg.MUTED_COLOR)
        spec.buttons.forEachIndexed { i, b ->
            val n = i + 1
            lines += join(Component.text("  $n.", Msg.PINK_COLOR), Component.text("[", NamedTextColor.GRAY).append(MiniText.parse(b.label)).append(Component.text("]", NamedTextColor.GRAY)),
                Component.text("→ " + b.actions.joinToString(" | "), Msg.MUTED_COLOR),
                button("↑", "/dialog button $id up $n", t("admin.bedrock.move-up")),
                button("↓", "/dialog button $id down $n", t("admin.bedrock.move-down")),
                button("✖", "/dialog button $id remove $n", t("admin.dialogs.build.button-remove-hover"), Msg.ERROR_COLOR))
        }
        lines += join(
            button(t("admin.dialogs.build.button-add"), "/dialog button $id add ", t("admin.dialogs.build.button-add-hover"), Msg.SUCCESS_COLOR, suggest = true),
            button(t("admin.dialogs.build.add-goodbye"), "/dialog button $id add ${t("admin.dialogs.build.goodbye")} | close", t("admin.dialogs.build.add-goodbye-hover")),
            button(t("admin.dialogs.build.add-quest"), "/dialog button $id add ${t("admin.dialogs.build.quest-label")} | quest", t("admin.dialogs.build.add-quest-hover")),
            button(t("admin.dialogs.build.add-goto"), "/dialog button $id add ${t("admin.dialogs.build.goto-label")} | dialog ", t("admin.dialogs.build.add-goto-hover"), suggest = true),
        )
        val then = spec.then.joinToString(" | ").ifEmpty { t("admin.dialogs.build.then-nothing") }
        lines += join(label(t("admin.dialogs.build.then")), Component.text(then, NamedTextColor.AQUA),
            option(t("admin.dialogs.build.then-quest"), spec.then == listOf("quest"), "/dialog then $id quest", t("admin.dialogs.build.then-quest-hover")),
            option(t("admin.dialogs.build.then-none"), spec.then.isEmpty(), "/dialog then $id none", t("admin.dialogs.build.then-none-hover")))
        lines += Component.empty()
        lines += join(
            button(t("admin.dialogs.build.try"), "/dialog open $id", t("admin.dialogs.click-try"), Msg.SUCCESS_COLOR),
            button(t("admin.dialogs.build.give-npc"), "/npc set <npc> dialog $id", t("admin.dialogs.build.give-npc-hover"), suggest = true),
            button(t("admin.dialogs.build.delete"), "/dialog delete $id", t("admin.dialogs.build.delete-hover"), Msg.ERROR_COLOR, suggest = true),
        )
        lines.forEach(sender::sendMessage)
        return 1
    }

    private fun label(text: String) = Component.text("$text:", NamedTextColor.WHITE)
    private fun option(label: String, selected: Boolean, command: String, hover: String) =
        button(if (selected) "✔ $label" else label, command, hover, if (selected) Msg.SUCCESS_COLOR else Msg.MUTED_COLOR)
    private fun button(label: String, command: String, hover: String, color: TextColor = Msg.LAVENDER_COLOR, suggest: Boolean = false): Component =
        Component.text("[$label]", color)
            .clickEvent(if (suggest) ClickEvent.suggestCommand(command) else ClickEvent.runCommand(command))
            .hoverEvent(HoverEvent.showText(Component.text(hover)))
    private fun join(vararg parts: Component) = Component.join(JoinConfiguration.separator(Component.space()), parts.toList())

    companion object {
        const val FILE = "made-in-game.yml"
        private val ID = Regex("[a-z0-9_-]{1,48}")
        private val HEADER = listOf(
            "Dialogs made with /dialog create (and changed with /dialog line, button, title, style, then).",
            "FemMobs rewrites this file on every change, so comments here aren't kept; hand-written dialogs belong in another file.",
        )
    }
}
