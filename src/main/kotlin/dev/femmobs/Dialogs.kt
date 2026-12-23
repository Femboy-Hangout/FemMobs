package dev.femmobs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.dialog.Dialog
import io.papermc.paper.dialog.DialogResponseView
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.body.DialogBody
import io.papermc.paper.registry.data.dialog.input.DialogInput
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput
import io.papermc.paper.registry.data.dialog.input.TextDialogInput
import io.papermc.paper.registry.data.dialog.type.DialogType
import net.kyori.adventure.key.Key
import net.kyori.adventure.sound.Sound
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickCallback
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.command.CommandSender
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import java.io.File
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import kotlin.random.Random

// ==================================================================== model

enum class DialogStyle { WINDOW, CHAT }

/** A line, button or field shown only when every condition in [conditions] holds (see [DialogFeature.check]). */
data class DialogLine(val text: String, val conditions: List<String>)

data class DialogButton(
    val label: String, val tooltip: String?, val actions: List<String>, val conditions: List<String>, val width: Int,
)

enum class InputType { TEXT, SELECT, CHECKBOX, NUMBER }

data class DialogInputSpec(
    val key: String, val type: InputType, val label: String, val conditions: List<String>, val width: Int,
    /** text: starting text; checkbox: "true"/"false"; number: starting value. */
    val initial: String?,
    val maxLength: Int, val maxLines: Int,
    /** select: value → display text; the first with initial wins. */
    val options: List<Triple<String, String, Boolean>>,
    val min: Float, val max: Float, val step: Float?,
)

/** Before showing a dialog: the first redirect whose conditions hold opens [to] instead. */
data class DialogRedirect(val conditions: List<String>, val to: String)

data class DialogSpec(
    val id: String,
    val file: String,
    val title: String?,
    val style: DialogStyle?,
    val lines: List<DialogLine>,
    val buttons: List<DialogButton>,
    val inputs: List<DialogInputSpec>,
    val close: String?,
    val closeActions: List<String>,
    val columns: Int,
    val canEscape: Boolean,
    val onOpen: List<String>,
    /** Actions right after the dialog is shown, e.g. `quest` to continue into the FemQuests conversation. */
    val then: List<String>,
    val redirects: List<DialogRedirect>,
    /** Small print under the answers (chat); a window shows it at the end of its text, above the buttons. */
    val footer: List<DialogLine> = emptyList(),
)

// ==================================================================== text

/** MiniMessage with `&a` style codes, shared by NPCs and dialogs. */
object MiniText {
    private val mm = MiniMessage.miniMessage()
    private val LEGACY = mapOf(
        "0" to "black", "1" to "dark_blue", "2" to "dark_green", "3" to "dark_aqua", "4" to "dark_red", "5" to "dark_purple",
        "6" to "gold", "7" to "gray", "8" to "dark_gray", "9" to "blue", "a" to "green", "b" to "aqua", "c" to "red",
        "d" to "light_purple", "e" to "yellow", "f" to "white",
    )

    fun legacyToMini(text: String): String {
        if ('&' !in text) return text
        // As in Minecraft's own & codes, a color ends bold/underline/scrambled/...: "&k!!!&4Hilda" scrambles only "!!!".
        var styled = false
        return Regex("&([0-9a-fk-or])", RegexOption.IGNORE_CASE).replace(text) { m ->
            when (val c = m.groupValues[1].lowercase()) {
                "l" -> { styled = true; "<bold>" }
                "o" -> { styled = true; "<italic>" }
                "n" -> { styled = true; "<underlined>" }
                "m" -> { styled = true; "<strikethrough>" }
                "k" -> { styled = true; "<obfuscated>" }
                "r" -> { styled = false; "<reset>" }
                else -> (if (styled) "<reset>" else "").also { styled = false } + "<${LEGACY[c]}>"
            }
        }
    }

    fun parse(text: String, resolver: TagResolver = TagResolver.empty()): Component = mm.deserialize(legacyToMini(text), resolver)
    fun plain(text: String): String = PlainTextComponentSerializer.plainText().serialize(parse(text))
    fun escape(text: String): String = mm.escapeTags(text)
}

// ==================================================================== memory

/**
 * What each player's conversations remember: a set of flags per player (`set met_jack`, `if: met_jack`),
 * stored in dialog-memory.yml. Saved a moment after a change, off the main threads.
 */
class DialogMemory(private val plugin: FemMobsPlugin, private val file: File) {
    private val flags = ConcurrentHashMap<UUID, MutableSet<String>>()
    private val dirty = AtomicBoolean(false)

    fun load() {
        // A change from the last 2 seconds isn't on disk yet: write it first, or a reload would forget it.
        if (dirty.get()) save()
        flags.clear()
        val yaml = YamlConfiguration.loadConfiguration(file)
        for (key in yaml.getKeys(false)) {
            val uuid = runCatching { UUID.fromString(key) }.getOrNull() ?: continue
            flags[uuid] = ConcurrentHashMap.newKeySet<String>().apply { addAll(yaml.getStringList(key).map { it.lowercase() }) }
        }
    }

    fun has(player: UUID, flag: String) = flags[player]?.contains(flag.lowercase()) == true
    fun all(player: UUID): Set<String> = flags[player]?.toSortedSet() ?: emptySet()

    fun set(player: UUID, flag: String) { if (flags.computeIfAbsent(player) { ConcurrentHashMap.newKeySet() }.add(flag.lowercase())) changed() }
    fun unset(player: UUID, flag: String) { if (flags[player]?.remove(flag.lowercase()) == true) changed() }
    fun clear(player: UUID) { if (flags.remove(player) != null) changed() }

    private fun changed() {
        if (dirty.compareAndSet(false, true)) {
            Bukkit.getAsyncScheduler().runDelayed(plugin, { save() }, 2, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    /** Writes the file now (also on shutdown). */
    fun save() {
        dirty.set(false)
        val yaml = YamlConfiguration()
        yaml.options().setHeader(listOf("What FemMobs conversations remember per player (UUID: flags). Edit with /dialog memory."))
        flags.entries.sortedBy { it.key }.filter { it.value.isNotEmpty() }.forEach { (uuid, set) -> yaml.set(uuid.toString(), set.sorted()) }
        synchronized(this) {
            runCatching { file.writeText(yaml.saveToString()) }.onFailure { plugin.logger.log(Level.WARNING, "Could not save dialog-memory.yml", it) }
        }
    }
}

// ==================================================================== loading

class DialogLoader(private val logger: java.util.logging.Logger) {
    /** Every dialog in every .yml file of [folder] (subfolders too). Later duplicates are skipped with a warning. */
    fun load(folder: File): Map<String, DialogSpec> {
        val result = LinkedHashMap<String, DialogSpec>()
        folder.walkTopDown().filter { it.isFile && it.extension.equals("yml", true) }.sortedBy { it.path }.forEach { file ->
            val yaml = runCatching { YamlConfiguration().apply { load(file) } }
                .onFailure { logger.warning("dialogs/${file.name}: not valid YAML, skipped: ${it.message}") }.getOrNull() ?: return@forEach
            // Files may wrap their dialogs in `dialogs:` (the old dialogs.yml layout) or list them at the top.
            val root = yaml.getConfigurationSection("dialogs") ?: yaml
            for (id in root.getKeys(false)) {
                val s = root.getConfigurationSection(id) ?: continue
                if (id in result) { logger.warning("dialogs/${file.name}: dialog '$id' already exists in ${result[id]!!.file}, skipped"); continue }
                runCatching { result[id] = read(id, file.name, s) }.onFailure { logger.warning("dialogs/${file.name}: dialog '$id' skipped: ${it.message}") }
            }
        }
        // Point out links to dialogs that don't exist.
        result.values.forEach { d ->
            val links = (d.buttons.flatMap { it.actions } + d.onOpen + d.then + d.closeActions).flatMap(::linkedDialogs) + d.redirects.map { it.to }
            links.filter { it !in result }.distinct().forEach { logger.warning("dialogs/${d.file}: '${d.id}' opens unknown dialog '$it'") }
            if (d.style == DialogStyle.CHAT && d.inputs.isNotEmpty()) logger.warning("dialogs/${d.file}: '${d.id}' has inputs, which only work with style: window")
        }
        return result
    }

    private fun linkedDialogs(action: String): List<String> {
        val type = action.trim().substringBefore(' ').lowercase()
        val value = action.trim().substringAfter(' ', "").trim()
        return when (type) {
            "dialog", "goto", "open_dialog" -> listOf(value)
            "random", "open_random_dialog" -> value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }

    private fun conditions(value: Any?): List<String> = when (value) {
        null -> emptyList()
        is List<*> -> value.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
        else -> listOfNotNull(value.toString().trim().takeIf(String::isNotEmpty))
    }

    private fun actions(map: Map<*, *>): List<String> {
        val list = when (val a = map["actions"] ?: map["action"]) {
            is List<*> -> a.mapNotNull { it?.toString() }
            null -> emptyList()
            else -> listOf(a.toString())
        }
        // `goto: other_dialog` is the short way to write a button that opens another dialog.
        return list + listOfNotNull(map["goto"]?.toString()?.let { "goto $it" })
    }

    private fun style(value: String?) = when (value?.lowercase()) {
        null, "" -> null
        "chat" -> DialogStyle.CHAT
        "window", "dialog", "screen" -> DialogStyle.WINDOW
        else -> error("style must be chat or window")
    }

    /** `text:` and `footer:`: one line, or a list of lines (each a string or `{text, if}`). */
    private fun lines(s: ConfigurationSection, key: String): List<DialogLine> = when {
        s.isList(key) -> s.getList(key)!!.mapNotNull { line ->
            when (line) {
                is Map<*, *> -> DialogLine(line["text"]?.toString() ?: "", conditions(line["if"]))
                null -> null
                else -> DialogLine(line.toString(), emptyList())
            }
        }
        s.isString(key) -> listOf(DialogLine(s.getString(key)!!, emptyList()))
        else -> emptyList()
    }

    private fun read(id: String, file: String, s: ConfigurationSection): DialogSpec {
        val lines = lines(s, "text")
        val buttons = s.getMapList("buttons").mapNotNull { b ->
            val label = b["label"]?.toString() ?: return@mapNotNull null
            // `permission:` is kept for the first dialogs.yml layout; it's the same as `if: permission <node>`.
            val conds = conditions(b["if"]) + listOfNotNull(b["permission"]?.toString()?.let { "permission $it" })
            DialogButton(label, b["tooltip"]?.toString(), actions(b), conds, (b["width"] as? Number)?.toInt()?.coerceIn(1, 1024) ?: 200)
        }
        val inputs = s.getMapList("inputs").mapNotNull { i ->
            val key = i["key"]?.toString() ?: return@mapNotNull null
            val type = when (i["type"]?.toString()?.lowercase() ?: "text") {
                "text" -> InputType.TEXT
                "select", "choice", "dropdown" -> InputType.SELECT
                "checkbox", "boolean", "toggle" -> InputType.CHECKBOX
                "number", "slider" -> InputType.NUMBER
                else -> error("input '$key': type must be text, select, checkbox or number")
            }
            val options = (i["options"] as? List<*>)?.mapNotNull { o ->
                when (o) {
                    is Map<*, *> -> Triple(o["value"]?.toString() ?: return@mapNotNull null, o["display"]?.toString() ?: o["value"].toString(), o["initial"] == true)
                    null -> null
                    else -> Triple(o.toString(), o.toString(), false)
                }
            } ?: emptyList()
            if (type == InputType.SELECT && options.isEmpty()) error("input '$key': a select needs options")
            DialogInputSpec(
                key = key, type = type, label = i["label"]?.toString() ?: key, conditions = conditions(i["if"]),
                width = (i["width"] as? Number)?.toInt()?.coerceIn(1, 1024) ?: 200, initial = i["initial"]?.toString(),
                maxLength = (i["max-length"] as? Number)?.toInt() ?: 32, maxLines = (i["max-lines"] as? Number)?.toInt() ?: 1,
                options = options,
                min = (i["min"] as? Number)?.toFloat() ?: 0f, max = (i["max"] as? Number)?.toFloat() ?: 10f, step = (i["step"] as? Number)?.toFloat(),
            )
        }
        val redirects = s.getMapList("redirect").mapNotNull { r ->
            DialogRedirect(conditions(r["if"]), r["to"]?.toString() ?: return@mapNotNull null)
        }
        return DialogSpec(
            id = id, file = file,
            title = s.getString("title"),
            style = style(s.getString("style")),
            lines = lines, buttons = buttons, inputs = inputs,
            close = s.getString("close"),
            closeActions = s.getStringList("close-actions"),
            columns = s.getInt("columns", 1).coerceIn(1, 4),
            canEscape = s.getBoolean("can-close-with-escape", true),
            onOpen = s.getStringList("on-open"),
            then = if (s.isList("then")) s.getStringList("then") else listOfNotNull(s.getString("then")),
            redirects = redirects,
            footer = lines(s, "footer"),
        )
    }
}

// ==================================================================== feature

/**
 * Dialogs and conversations: the .yml files in `plugins/FemMobs/dialogs/`, shown as a dialog window or as NPC lines in chat with
 * clickable answers. Lines, buttons and fields can depend on conditions (memory flags, permissions, chance, text
 * matches); redirects send a player to another dialog (e.g. "already met"). Actions are shared with NPC clicks.
 */
class DialogFeature(private val plugin: FemMobsPlugin, dataFolder: File) : Listener {
    val folder = File(dataFolder, "dialogs")
    /** Which bundled files were copied before, so a file you delete doesn't come back. */
    private val bundledMarker = File(dataFolder, "dialogs/.bundled")
    private val loader = DialogLoader(plugin.logger)
    val memory = DialogMemory(plugin, File(dataFolder, "dialog-memory.yml"))
    val quests = QuestBridge(plugin)

    @Volatile private var dialogs: Map<String, DialogSpec> = emptyMap()
    private val sessions = ConcurrentHashMap<UUID, Long>()
    private val counter = AtomicLong()

    private class Settings(
        val style: DialogStyle, val timeout: Duration, val chatLine: String, val chatButton: String,
        val chatHover: String, val expired: String, val defaultClose: String,
    )
    @Volatile private var settings = Settings(DialogStyle.CHAT, Duration.ofMinutes(5), DEFAULT_CHAT_LINE, DEFAULT_CHAT_BUTTON,
        DEFAULT_CHAT_HOVER, DEFAULT_EXPIRED, "Goodbye")

    val count get() = dialogs.size
    fun ids(): Set<String> = dialogs.keys
    fun has(id: String) = id in dialogs
    fun spec(id: String): DialogSpec? = dialogs[id]

    /** `/dialog create <id> <npc>`: set by the NPC feature to give the new dialog to that NPC. */
    @Volatile var onCreatedForNpc: ((CommandSender, String, String) -> Unit)? = null
    private val builder = DialogBuilder(this, plugin)

    /** Reads the dialog files again (after a /dialog change), leaving settings and memory alone. */
    fun reloadDialogs() { dialogs = loader.load(folder) }

    fun load() {
        // Each bundled file is copied once (also to servers that already have dialogs); deleted ones stay deleted.
        folder.mkdirs()
        val copied = if (bundledMarker.exists()) bundledMarker.readLines().map { it.trim() }.toMutableSet() else mutableSetOf()
        val fresh = BUNDLED.filter { it !in copied }
        if (fresh.isNotEmpty()) {
            fresh.filter { !File(folder, it).exists() }.forEach { plugin.saveResource("dialogs/$it", false) }
            copied += fresh
            runCatching { bundledMarker.writeText(copied.sorted().joinToString("\n") + "\n") }
        }
        val c = plugin.config
        settings = Settings(
            style = if (c.getString("dialogs.default-style", "chat").equals("window", true)) DialogStyle.WINDOW else DialogStyle.CHAT,
            timeout = Duration.ofSeconds(c.getLong("dialogs.answer-timeout-seconds", 300).coerceAtLeast(10)),
            chatLine = c.getString("dialogs.chat.line") ?: DEFAULT_CHAT_LINE,
            chatButton = c.getString("dialogs.chat.button") ?: DEFAULT_CHAT_BUTTON,
            chatHover = c.getString("dialogs.chat.button-hover") ?: DEFAULT_CHAT_HOVER,
            expired = c.getString("dialogs.chat.expired") ?: DEFAULT_EXPIRED,
            defaultClose = c.getString("dialogs.close-button") ?: "Goodbye",
        )
        dialogs = loader.load(folder)
        memory.load()
    }

    fun shutdown() = memory.save()

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) { sessions.remove(event.player.uniqueId) }

    // ---------------------------------------------------------------- context and text

    /** Who is talking: the NPC (if any) and what the player entered in the dialog's fields. */
    class Context(val npc: NpcSpec?, val inputs: Map<String, String> = emptyMap())

    private val papi: java.lang.reflect.Method? by lazy {
        runCatching {
            if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI")?.isEnabled != true) return@runCatching null
            Class.forName("me.clip.placeholderapi.PlaceholderAPI").getMethod("setPlaceholders", OfflinePlayer::class.java, String::class.java)
        }.getOrNull()
    }

    /** `{player}`, `{npc}`, `{<input key>}` and PlaceholderAPI `%...%` filled in. Input values are escaped for MiniMessage when [mini]. */
    private fun fill(text: String, player: Player, ctx: Context, mini: Boolean): String {
        var out = text.replace("{player}", player.name).replace("%player%", player.name)
            .replace("{uuid}", player.uniqueId.toString()).replace("{npc}", ctx.npc?.id ?: "")
        ctx.inputs.forEach { (k, v) ->
            val clean = v.replace(Regex("[\\r\\n\\u0000-\\u001f]"), " ")
            out = out.replace("{$k}", if (mini) MiniText.escape(clean) else clean)
        }
        if ('%' in out) papi?.let { m -> out = runCatching { m.invoke(null, player, out) as String }.getOrDefault(out) }
        return out
    }

    private fun resolver(player: Player, ctx: Context) = TagResolver.resolver(
        Placeholder.unparsed("player", player.name),
        Placeholder.component("npc", ctx.npc?.let { MiniText.parse(it.name) } ?: Component.empty()),
    )

    fun text(text: String, player: Player, ctx: Context): Component = MiniText.parse(fill(text, player, ctx, true), resolver(player, ctx))

    private fun command(text: String, player: Player, ctx: Context) =
        fill(text, player, ctx, false).replace("<player>", player.name).replace("<npc>", ctx.npc?.id ?: "").trim().removePrefix("/")

    // ---------------------------------------------------------------- conditions

    /**
     * One condition: `flag <name>` (or just the name), `permission <node>`, `chance <0-1>`, `match <a> = <b>`
     * (after placeholders, ignoring case), `quest-npc` (the NPC gives out a questline), `bedrock` (player is on
     * Bedrock via Geyser/Floodgate). `!` in front negates.
     */
    fun check(player: Player, condition: String, ctx: Context): Boolean {
        var c = condition.trim()
        var negate = false
        while (c.startsWith("!")) { negate = !negate; c = c.drop(1).trim() }
        if (c.startsWith("not ", true)) { negate = !negate; c = c.drop(4).trim() }
        val word = c.substringBefore(' ').lowercase()
        val rest = c.substringAfter(' ', "").trim()
        val result = when (word) {
            "flag", "has", "remembers" -> memory.has(player.uniqueId, rest)
            "permission", "perm" -> player.hasPermission(rest)
            "chance" -> Random.nextDouble() < (rest.removeSuffix("%").toDoubleOrNull()?.let { if (rest.endsWith("%")) it / 100 else it } ?: 0.0)
            "match" -> {
                val parts = rest.split("=", limit = 2)
                parts.size == 2 && fill(parts[0], player, ctx, false).trim().equals(fill(parts[1], player, ctx, false).trim(), true)
            }
            "quest-npc" -> ctx.npc?.quest != null
            "bedrock", "geyser" -> Bedrock.isBedrock(player)
            else -> if (rest.isEmpty()) memory.has(player.uniqueId, c) else {
                plugin.logger.warning("Unknown dialog condition '$condition'"); false
            }
        }
        return result != negate
    }

    private fun allTrue(player: Player, conditions: List<String>, ctx: Context) = conditions.all { check(player, it, ctx) }

    // ---------------------------------------------------------------- actions

    /**
     * Runs actions in order: message, command (as the player), console, sound, dialog/goto, random, quest [line],
     * set/unset <flag>, server <name>, close. FancyDialogs' names (player_command, open_dialog, ...) work too.
     * Player thread.
     */
    fun run(player: Player, ctx: Context, actions: List<String>) {
        for (raw in actions) {
            val action = raw.trim()
            val type = action.substringBefore(' ').lowercase()
            val value = action.substringAfter(' ', "").trim()
            try {
                when (type) {
                    "message" -> player.sendMessage(text(value, player, ctx))
                    "command", "player_command" -> player.performCommand(command(value, player, ctx))
                    "console", "console_command" -> {
                        val cmd = command(value, player, ctx)
                        Bukkit.getGlobalRegionScheduler().execute(plugin) { Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd) }
                    }
                    "sound", "play_sound" -> {
                        val parts = value.split(' ')
                        player.playSound(Sound.sound(Key.key(parts[0].lowercase()), Sound.Source.NEUTRAL,
                            parts.getOrNull(1)?.toFloatOrNull() ?: 1f, parts.getOrNull(2)?.toFloatOrNull() ?: 1f))
                    }
                    "dialog", "goto", "open_dialog" -> open(player, value, ctx)
                    "random", "open_random_dialog" -> value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                        .randomOrNull()?.let { open(player, it, ctx) }
                    "quest" -> {
                        val line = value.ifBlank { ctx.npc?.quest ?: "" }
                        if (line.isBlank()) plugin.logger.warning("'quest' action without a questline (NPC ${ctx.npc?.id ?: "-"})")
                        else if (!quests.open(player, line)) player.reply("dialogs.quests-unavailable", tone = Msg.Tone.ERROR)
                    }
                    "set", "remember" -> memory.set(player.uniqueId, fill(value, player, ctx, false))
                    "unset", "forget" -> memory.unset(player.uniqueId, fill(value, player, ctx, false))
                    "server", "send_to_server" -> sendToServer(player, value)
                    "close" -> {
                        if (Bedrock.isBedrock(player)) Bedrock.closeForm(player)
                        else if (ViaSupport.supportsDialogs(player)) runCatching { player.closeDialog() }
                    }
                    "" -> {}
                    else -> plugin.logger.warning("Unknown action '$raw' (NPC ${ctx.npc?.id ?: "-"})")
                }
            } catch (error: Exception) {
                plugin.logger.log(Level.WARNING, "Action '$raw' failed for ${player.name}", error)
            }
        }
    }

    private fun sendToServer(player: Player, server: String) {
        val messenger = Bukkit.getMessenger()
        if (!messenger.isOutgoingChannelRegistered(plugin, "BungeeCord")) messenger.registerOutgoingPluginChannel(plugin, "BungeeCord")
        val out = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(out).use { it.writeUTF("Connect"); it.writeUTF(server) }
        player.sendPluginMessage(plugin, "BungeeCord", out.toByteArray())
    }

    // ---------------------------------------------------------------- showing

    /** Opens dialog [id] for [player], following redirects and running its `on-open` actions. Player thread. */
    fun open(player: Player, id: String, ctx: Context, depth: Int = 0) {
        val dialog = dialogs[id] ?: run { plugin.logger.warning("Unknown dialog '$id' (NPC ${ctx.npc?.id ?: "-"})"); return }
        if (depth > 10) { plugin.logger.warning("Dialog '$id': more than 10 redirects in a row, stopped"); return }
        dialog.redirects.firstOrNull { allTrue(player, it.conditions, ctx) }?.let { return open(player, it.to, ctx, depth + 1) }
        val session = counter.incrementAndGet()
        sessions[player.uniqueId] = session
        // on-open may remember things ("met_jack"); the page itself is drawn from before that, so a first
        // meeting still shows its first-meeting lines.
        val lines = dialog.lines.filter { allTrue(player, it.conditions, ctx) }.map { text(it.text, player, ctx) }
        val buttons = dialog.buttons.filter { allTrue(player, it.conditions, ctx) }
        val inputs = dialog.inputs.filter { allTrue(player, it.conditions, ctx) }
        val footer = dialog.footer.filter { allTrue(player, it.conditions, ctx) }.map { text(it.text, player, ctx) }
        val title = text(dialog.title ?: ctx.npc?.name ?: dialog.id, player, ctx)
        if (dialog.onOpen.isNotEmpty()) run(player, ctx, dialog.onOpen.filterNot { linksElsewhere(it) })
        val style = dialog.style ?: settings.style
        when {
            // Bedrock players can't click chat answers: anything to answer comes as a Bedrock form.
            (buttons.isNotEmpty() || style == DialogStyle.WINDOW) && Bedrock.isBedrock(player) ->
                showBedrock(player, dialog, ctx, session, title, lines + footer, buttons, if (style == DialogStyle.WINDOW) inputs else emptyList(), style)
            // Older ViaVersion Java clients (< 1.21.6 / protocol 771) don't support native Dialog windows: degrade to chat.
            style == DialogStyle.WINDOW && ViaSupport.supportsDialogs(player) ->
                showWindow(player, dialog, ctx, session, title, lines + footer, buttons, inputs)
            else -> showChat(player, ctx, session, title, lines, buttons, footer)
        }
        // After the lines: e.g. `then: quest` continues straight into the FemQuests conversation.
        val after = dialog.onOpen.filter { linksElsewhere(it) } + dialog.then
        if (after.isNotEmpty()) run(player, ctx, after)
    }

    private fun linksElsewhere(action: String) = action.trim().substringBefore(' ').lowercase() in
        setOf("dialog", "goto", "open_dialog", "random", "open_random_dialog", "quest", "close")

    private fun showWindow(
        player: Player, dialog: DialogSpec, ctx: Context, session: Long, title: Component,
        lines: List<Component>, buttons: List<DialogButton>, inputs: List<DialogInputSpec>,
    ) {
        val base = DialogBase.builder(title)
            .canCloseWithEscape(dialog.canEscape)
            .afterAction(DialogBase.DialogAfterAction.CLOSE)
            .body(lines.map { DialogBody.plainMessage(it, 300) })
            .inputs(inputs.map { input(it, player, ctx) })
            .build()
        val options = ClickCallback.Options.builder().uses(1).lifetime(settings.timeout).build()
        fun callback(actions: List<String>) = DialogAction.customClick({ response, audience ->
            (audience as? Player)?.let { press(it, session, ctx, actions, values(response, inputs)) }
        }, options)
        val close = ActionButton.create(text(dialog.close ?: settings.defaultClose, player, ctx), null, 150,
            if (dialog.closeActions.isEmpty()) null else callback(dialog.closeActions))
        val type = if (buttons.isEmpty()) DialogType.notice(close) else DialogType.multiAction(
            buttons.map { b -> ActionButton.create(text(b.label, player, ctx), b.tooltip?.let { text(it, player, ctx) }, b.width, callback(b.actions)) },
            close, dialog.columns,
        )
        player.showDialog(Dialog.create { it.empty().base(base).type(type) })
    }

    /** The same dialog as a Bedrock form (see [BedrockForms]): its text, fields, answers and, for windows, the close button. */
    private fun showBedrock(
        player: Player, dialog: DialogSpec, ctx: Context, session: Long, title: Component,
        lines: List<Component>, buttons: List<DialogButton>, inputs: List<DialogInputSpec>, style: DialogStyle,
    ) {
        val fields = inputs.map { spec ->
            val label = text(spec.label, player, ctx)
            when (spec.type) {
                InputType.TEXT -> BedrockForms.Field.Text(spec.key, label, spec.initial?.let { fill(it, player, ctx, false) } ?: "")
                InputType.SELECT -> BedrockForms.Field.Select(spec.key, label, spec.options.map { (value, display, _) -> value to text(display, player, ctx) },
                    spec.options.indexOfFirst { it.third }.coerceAtLeast(0))
                InputType.CHECKBOX -> BedrockForms.Field.Toggle(spec.key, label, spec.initial.toBoolean())
                InputType.NUMBER -> BedrockForms.Field.Slider(spec.key, label, spec.min, spec.max, spec.step, spec.initial?.toFloatOrNull())
            }
        }
        val answers = buttons.map { b ->
            BedrockForms.Answer(text(b.label, player, ctx), b.tooltip?.let { text(it, player, ctx) }) { values ->
                press(player, session, ctx, b.actions, values)
            }
        }.toMutableList()
        // A window's close button (Goodbye) is an answer too; chat conversations have none.
        if (style == DialogStyle.WINDOW) answers += BedrockForms.Answer(text(dialog.close ?: settings.defaultClose, player, ctx)) { values ->
            if (dialog.closeActions.isNotEmpty()) press(player, session, ctx, dialog.closeActions, values)
        }
        val closed: (() -> Unit)? = if (style == DialogStyle.WINDOW && dialog.closeActions.isNotEmpty()) {
            { press(player, session, ctx, dialog.closeActions, emptyMap()) }
        } else null
        BedrockForms.show(player, title, lines, fields, answers, closed)
    }

    private fun input(spec: DialogInputSpec, player: Player, ctx: Context): DialogInput {
        val label = text(spec.label, player, ctx)
        return when (spec.type) {
            InputType.TEXT -> DialogInput.text(spec.key, label).width(spec.width)
                .initial(spec.initial?.let { fill(it, player, ctx, false) } ?: "")
                .maxLength(spec.maxLength.coerceAtLeast(1))
                .apply { if (spec.maxLines > 1) multiline(TextDialogInput.MultilineOptions.create(spec.maxLines, null)) }
                .build()
            InputType.SELECT -> {
                val initial = spec.options.indexOfFirst { it.third }.coerceAtLeast(0)
                DialogInput.singleOption(spec.key, label, spec.options.mapIndexed { i, (value, display, _) ->
                    SingleOptionDialogInput.OptionEntry.create(value, text(display, player, ctx), i == initial)
                }).width(spec.width).build()
            }
            InputType.CHECKBOX -> DialogInput.bool(spec.key, label).initial(spec.initial.toBoolean()).build()
            InputType.NUMBER -> DialogInput.numberRange(spec.key, label, spec.min, spec.max).width(spec.width)
                .apply { spec.initial?.toFloatOrNull()?.let { initial(it.coerceIn(spec.min, spec.max)) }; spec.step?.let { step(it) } }
                .build()
        }
    }

    private fun values(response: DialogResponseView, inputs: List<DialogInputSpec>): Map<String, String> = inputs.associate { spec ->
        spec.key to when (spec.type) {
            InputType.TEXT, InputType.SELECT -> response.getText(spec.key) ?: ""
            InputType.CHECKBOX -> (response.getBoolean(spec.key) ?: false).toString()
            InputType.NUMBER -> response.getFloat(spec.key)?.let { if (it % 1f == 0f) it.toInt().toString() else it.toString() } ?: ""
        }
    }

    private fun showChat(player: Player, ctx: Context, session: Long, title: Component, lines: List<Component>, buttons: List<DialogButton>,
        footer: List<Component>,
    ) {
        // Nothing to say (e.g. a greeting only for the first meeting): print nothing, `then:` takes over.
        if (lines.isEmpty() && buttons.isEmpty() && footer.isEmpty()) return
        val mm = MiniMessage.miniMessage()
        player.sendMessage(Component.empty())
        lines.forEach { player.sendMessage(mm.deserialize(settings.chatLine, Placeholder.component("npc", title), Placeholder.component("text", it))) }
        if (buttons.isEmpty()) { footer.forEach { player.sendMessage(Component.text("  ").append(it)) }; return }
        var row = Component.text("  ")
        buttons.forEachIndexed { i, b ->
            if (i > 0) row = row.append(Component.text("  "))
            val label = mm.deserialize(settings.chatButton, Placeholder.component("text", text(b.label, player, ctx)))
                .clickEvent(ClickEvent.callback({ audience -> (audience as? Player)?.let { press(it, session, ctx, b.actions, ctx.inputs) } }) {
                    it.uses(1).lifetime(settings.timeout)
                })
                .hoverEvent(HoverEvent.showText(b.tooltip?.let { text(it, player, ctx) } ?: MiniText.parse(settings.chatHover)))
            row = row.append(label)
        }
        player.sendMessage(row)
        footer.forEach { player.sendMessage(Component.text("  ").append(it)) }
    }

    /** A button was clicked; only the newest dialog's buttons count. Inputs carry over to the next dialog. */
    private fun press(player: Player, session: Long, ctx: Context, actions: List<String>, inputs: Map<String, String>) {
        player.scheduler.run(plugin, {
            if (sessions[player.uniqueId] != session) { player.sendMessage(MiniText.parse(settings.expired)); return@run }
            sessions.remove(player.uniqueId)
            run(player, Context(ctx.npc, ctx.inputs + inputs), actions)
        }, null)
    }

    // ---------------------------------------------------------------- commands

    private val dialogSuggestions = SuggestionProvider<CommandSourceStack> { _, b ->
        dialogs.keys.filter { it.startsWith(b.remainingLowerCase) }.forEach(b::suggest); b.buildFuture()
    }
    private val playerSuggestions = SuggestionProvider<CommandSourceStack> { _, b ->
        Bukkit.getOnlinePlayers().map { it.name }.filter { it.lowercase().startsWith(b.remainingLowerCase.removePrefix("\"")) }
            .forEach { b.suggest(StringArgumentType.escapeIfRequired(it)) }
        b.buildFuture()
    }
    private fun CommandContext<CommandSourceStack>.str(name: String) = StringArgumentType.getString(this, name)
    private val CommandContext<CommandSourceStack>.sender: CommandSender get() = source.sender

    fun command(): LiteralArgumentBuilder<CommandSourceStack> = builder.addTo(Commands.literal("dialog"))
        .executes { ctx -> help(ctx.sender); 1 }
        .then(Commands.literal("list").executes { ctx -> list(ctx.sender) })
        .then(Commands.literal("open").then(Commands.argument("dialog", StringArgumentType.word()).suggests(dialogSuggestions)
            .executes { ctx -> openCommand(ctx.sender, ctx.str("dialog"), null) }
            .then(Commands.argument("player", StringArgumentType.string()).suggests(playerSuggestions)
                .executes { ctx -> openCommand(ctx.sender, ctx.str("dialog"), ctx.str("player")) })))
        .then(Commands.literal("import").executes { ctx -> import(ctx.sender) })
        .then(Commands.literal("memory").then(Commands.argument("player", StringArgumentType.string()).suggests(playerSuggestions)
            .executes { ctx -> memoryShow(ctx.sender, ctx.str("player")) }
            .then(Commands.literal("set").then(Commands.argument("flag", StringArgumentType.word())
                .executes { ctx -> memoryEdit(ctx.sender, ctx.str("player")) { memory.set(it, ctx.str("flag")) } }))
            .then(Commands.literal("unset").then(Commands.argument("flag", StringArgumentType.word())
                .executes { ctx -> memoryEdit(ctx.sender, ctx.str("player")) { memory.unset(it, ctx.str("flag")) } }))
            .then(Commands.literal("clear").executes { ctx -> memoryEdit(ctx.sender, ctx.str("player")) { memory.clear(it) } })))

    private fun help(sender: CommandSender) {
        sender.sendMessage(Msg.text("admin.dialogs.title", "count" to dialogs.size, tone = Msg.Tone.INFO))
        listOf(
            "/dialog list" to "admin.dialogs.help-list",
            "/dialog create <id> [npc]" to "admin.dialogs.help-create",
            "/dialog edit <id>" to "admin.dialogs.help-edit",
            "/dialog line <id> add <text>" to "admin.dialogs.help-line",
            "/dialog button <id> add <label> | <action>" to "admin.dialogs.help-button",
            "/dialog title <id> <text>" to "admin.dialogs.help-title",
            "/dialog style <id> <chat|window|default>" to "admin.dialogs.help-style",
            "/dialog then <id> <quest|none>" to "admin.dialogs.help-then",
            "/dialog delete <id>" to "admin.dialogs.help-delete",
            "/dialog open <dialog> [player]" to "admin.dialogs.help-open",
            "/dialog memory <player> [set|unset|clear]" to "admin.dialogs.help-memory",
            "/dialog import" to "admin.dialogs.help-import",
            "/femmobs reload" to "admin.dialogs.help-reload",
        ).forEach { (c, key) -> sender.sendMessage(Msg.commandText(c, key)) }
    }

    private fun list(sender: CommandSender): Int {
        if (dialogs.isEmpty()) { sender.reply("admin.dialogs.none"); return 1 }
        val sorted = dialogs.values.sortedWith(compareBy({ it.file }, { it.id }))
        if (sender is Player && Bedrock.isBedrock(sender) && BedrockForms.usable()) {
            val buttons = sorted.map { d ->
                val meta = meta(d)
                BedrockForms.Button(d.id, meta) {
                    sender.scheduler.run(plugin, { open(sender, d.id, Context(null)) }, null)
                }
            }
            BedrockForms.simple(sender, t("admin.dialogs.list-title", "count" to dialogs.size), t("admin.dialogs.tap"), buttons)
            return 1
        }
        sender.sendMessage(Msg.text("admin.dialogs.list-title", "count" to dialogs.size, tone = Msg.Tone.INFO))
        sorted.forEach { d ->
            sender.sendMessage(Msg.entry(d.id, meta(d), "/dialog open ${d.id}", run = true, hover = t("admin.dialogs.click-try")))
        }
        return 1
    }

    /** "examples.yml · chat · 3 button(s)" */
    private fun meta(d: DialogSpec): String =
        "${d.file} · ${(d.style ?: settings.style).name.lowercase()} · " + t("admin.dialogs.buttons", "count" to d.buttons.size) +
            if (d.inputs.isNotEmpty()) " · " + t("admin.dialogs.fields", "count" to d.inputs.size) else ""

    private fun findOnlinePlayer(name: String): Player? =
        Bukkit.getPlayerExact(name) ?: Bukkit.getOnlinePlayers().firstOrNull { it.name.equals(name, ignoreCase = true) }

    private fun openCommand(sender: CommandSender, id: String, playerName: String?): Int {
        if (id !in dialogs) { sender.reply("admin.dialogs.unknown", "dialog" to id); return 0 }
        val target = if (playerName != null) {
            findOnlinePlayer(playerName) ?: run { sender.reply("admin.dialogs.player-offline", "player" to playerName); return 0 }
        } else {
            sender as? Player ?: run { sender.reply("admin.dialogs.name-a-player"); return 0 }
        }
        target.scheduler.run(plugin, { open(target, id, Context(null)) }, null)
        return 1
    }

    /** An online player, a player who joined before, or a UUID. */
    private fun offline(sender: CommandSender, name: String): UUID? =
        runCatching { UUID.fromString(name) }.getOrNull()
            ?: (findOnlinePlayer(name) ?: Bukkit.getOfflinePlayerIfCached(name))?.uniqueId
            ?: run { sender.reply("admin.dialogs.unknown-player", "player" to name); null }

    private fun memoryShow(sender: CommandSender, name: String): Int {
        val uuid = offline(sender, name) ?: return 0
        val flags = memory.all(uuid)
        sender.sendMessage(Msg.text("admin.dialogs.memory-title", "player" to name, "count" to flags.size, tone = Msg.Tone.INFO))
        sender.sendMessage(if (flags.isEmpty()) Msg.detailText("admin.dialogs.memory-empty") else Msg.detail(flags.joinToString(", ")))
        return 1
    }

    private fun memoryEdit(sender: CommandSender, name: String, change: (UUID) -> Unit): Int {
        val uuid = offline(sender, name) ?: return 0
        change(uuid)
        return memoryShow(sender, name)
    }

    // ---------------------------------------------------------------- FancyDialogs import

    /**
     * Converts FancyDialogs JSON dialogs (from plugins/FancyDialogs/data/dialogs/ and plugins/FemMobs/dialogs/import/)
     * into dialogs/fancydialogs.yml. Dialogs whose id already exists are skipped. Runs off the main threads.
     */
    private fun import(sender: CommandSender): Int {
        Bukkit.getAsyncScheduler().runNow(plugin) {
            val sources = listOf(File(plugin.dataFolder.parentFile, "FancyDialogs/data/dialogs"), File(folder, "import"))
            val files = sources.flatMap { dir -> dir.listFiles { f -> f.extension.equals("json", true) }?.toList() ?: emptyList() }
            if (files.isEmpty()) {
                plugin.tellText(sender, "admin.dialogs.import-none")
                return@runNow
            }
            val target = File(folder, "fancydialogs.yml")
            val yaml = if (target.exists()) YamlConfiguration.loadConfiguration(target) else YamlConfiguration()
            val added = mutableListOf<String>(); val skipped = mutableListOf<String>()
            for (file in files.sortedBy { it.name }) {
                runCatching {
                    val json = JsonParser.parseString(file.readText()).asJsonObject
                    val id = json.get("id")?.asString ?: file.nameWithoutExtension
                    if (id in dialogs || yaml.contains(id)) { skipped += id; return@runCatching }
                    convert(json, yaml.createSection(id))
                    added += id
                }.onFailure { plugin.logger.warning("Import of ${file.name} failed: ${it.message}"); skipped += file.name }
            }
            if (added.isNotEmpty()) {
                yaml.options().setHeader(listOf("Converted from FancyDialogs by /dialog import. Edit freely; see README.md (Dialogs)."))
                target.writeText(yaml.saveToString())
            }
            plugin.tellText(sender, "admin.dialogs.imported", "count" to added.size,
                "list" to if (added.isEmpty()) "" else ": " + added.joinToString(", "),
                "skipped" to if (skipped.isEmpty()) Component.empty() else Texts.parse("admin.dialogs.import-skipped", "list" to skipped.joinToString(", ")),
                "reload" to if (added.isEmpty()) Component.empty() else Texts.parse("admin.dialogs.import-reload"))
        }
        return 1
    }

    private fun convert(json: JsonObject, out: ConfigurationSection) {
        fun str(o: JsonObject, k: String) = o.get(k)?.takeIf { !it.isJsonNull }?.asString
        fun conditions(o: JsonObject): List<String> {
            val r = o.getAsJsonObject("requirements") ?: return emptyList()
            return when (str(r, "type")?.lowercase()) {
                "permission" -> listOfNotNull(str(r, "permission")?.let { "permission $it" })
                "stringmatch" -> listOf("match ${str(r, "input") ?: ""} = ${str(r, "output") ?: ""}")
                else -> emptyList()
            }
        }
        fun actions(o: JsonObject): List<String> = o.getAsJsonArray("actions")?.mapNotNull { a ->
            val obj = a.asJsonObject
            val data = str(obj, "data") ?: ""
            when (str(obj, "name")?.lowercase()) {
                "message" -> "message $data"
                "player_command" -> "command $data"
                "console_command" -> "console $data"
                "open_dialog" -> "goto $data"
                "open_random_dialog" -> "random $data"
                "send_to_server" -> "server $data"
                else -> { plugin.logger.warning("Import: unknown FancyDialogs action '${str(obj, "name")}' dropped"); null }
            }
        } ?: emptyList()

        str(json, "title")?.let { out.set("title", it) }
        out.set("style", "window")
        json.get("canCloseWithEscape")?.let { if (!it.asBoolean) out.set("can-close-with-escape", false) }
        json.getAsJsonArray("body")?.mapNotNull { b -> b.asJsonObject.get("text")?.asString }?.let { out.set("text", it) }
        val inputs = mutableListOf<Map<String, Any?>>()
        json.getAsJsonObject("inputs")?.let { i ->
            val fields = mutableListOf<Pair<Int, Map<String, Any?>>>()
            i.getAsJsonArray("textFields")?.forEach { f ->
                val o = f.asJsonObject
                fields += (o.get("order")?.asInt ?: 0) to linkedMapOf(
                    "key" to str(o, "key"), "type" to "text", "label" to str(o, "label"), "initial" to str(o, "placeholder"),
                    "max-length" to o.get("maxLength")?.asInt, "max-lines" to o.get("maxLines")?.asInt,
                    "if" to conditions(o).ifEmpty { null },
                ).filterValues { it != null }
            }
            i.getAsJsonArray("selects")?.forEach { f ->
                val o = f.asJsonObject
                fields += (o.get("order")?.asInt ?: 0) to linkedMapOf(
                    "key" to str(o, "key"), "type" to "select", "label" to str(o, "label"),
                    "options" to o.getAsJsonArray("options")?.map { opt ->
                        val oo = opt.asJsonObject
                        linkedMapOf("value" to str(oo, "value"), "display" to str(oo, "display"), "initial" to (oo.get("initial")?.asBoolean ?: false))
                    },
                    "if" to conditions(o).ifEmpty { null },
                ).filterValues { it != null }
            }
            inputs += fields.sortedBy { it.first }.map { it.second }
        }
        if (inputs.isNotEmpty()) out.set("inputs", inputs)
        json.getAsJsonArray("buttons")?.map { b ->
            val o = b.asJsonObject
            linkedMapOf<String, Any?>(
                "label" to str(o, "label"), "tooltip" to str(o, "tooltip"), "width" to o.get("width")?.asInt,
                "if" to conditions(o).ifEmpty { null }, "actions" to actions(o),
            ).filterValues { it != null }
        }?.let { out.set("buttons", it) }
        json.getAsJsonObject("exitAction")?.let { e ->
            str(e, "label")?.let { out.set("close", it) }
            actions(e).takeIf { it.isNotEmpty() }?.let { out.set("close-actions", it) }
        }
        json.get("columns")?.asInt?.let { if (it != 1) out.set("columns", it) }
    }

    companion object {
        // The same look as FemQuests' conversations (its messages.yml `conversation:`), so both read as one.
        private const val DEFAULT_CHAT_LINE = "<#ff7eb6><npc></#ff7eb6> <dark_gray>»</dark_gray> <white><text></white>"
        private const val DEFAULT_CHAT_BUTTON = "<dark_gray>[</dark_gray> <#c084fc><text></#c084fc> <dark_gray>]</dark_gray>"
        private const val DEFAULT_CHAT_HOVER = "<#a1a1aa>Click to answer"
        private const val DEFAULT_EXPIRED = "<#ff7eb6>✦</#ff7eb6> <#a1a1aa>That conversation is over. Talk to the NPC again.</#a1a1aa>"
        /** Bundled into dialogs/ on first start. None: a server writes its own (docs/npcs-and-dialogs.md has every option). */
        val BUNDLED = emptyList<String>()
    }
}
