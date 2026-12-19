package dev.femmobs

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import java.io.File

/**
 * messages.yml, read once per load: the server's copy and the jar's. Every text is looked up by its key; a key the
 * server's file doesn't have uses the jar's text (FemMobs never writes new keys into the server's file).
 *
 * Texts are MiniMessage. Values (names, numbers, ids) always go in as `<placeholder>` tags and are never parsed, so a
 * name with `<` in it can't inject formatting. The look around a text (the `[FemMobs]` prefix, the `✦`/`▸` markers,
 * the colour of a reply) stays in code ([Msg]); messages.yml holds only the words.
 */
object Texts {
    @Volatile var server: YamlConfiguration = YamlConfiguration(); private set
    @Volatile var bundled: YamlConfiguration = YamlConfiguration(); private set
    private val mm = MiniMessage.miniMessage()

    /** Message path to its previous bundled text: a server text still at it gets the new one. */
    private val OLD_DEFAULTS = mapOf(
        // 2.2.1: the reminders say where the event is.
        "events.warning" to "<difficulty> <gold>⚔ <event></gold> <gray>· <yellow><time> left</yellow> · <white><mobs></white> mobs</gray>",
    )

    /** Reads messages.yml (written from the jar the first time) and the jar's copy. */
    fun load(plugin: JavaPlugin) {
        val jar = YamlConfiguration()
        plugin.getResource("messages.yml")!!.bufferedReader().use { jar.load(it) }
        val file = File(plugin.dataFolder, "messages.yml")
        if (!file.exists()) plugin.saveResource("messages.yml", false)
        val yaml = YamlConfiguration.loadConfiguration(file)
        var upgraded = false
        for ((path, old) in OLD_DEFAULTS) {
            if (yaml.getString(path) == old) { yaml.set(path, jar.getString(path)); upgraded = true }
        }
        if (upgraded) runCatching { yaml.save(file) }
        bundled = jar
        server = yaml
    }

    /** For tests: use [yaml] as both copies. */
    internal fun useForTests(yaml: YamlConfiguration) { bundled = yaml; server = yaml }

    /** A text the server set to "" (turned off): [Msg] helpers that send a line send nothing. */
    fun isOff(key: String): Boolean = raw(key).isEmpty()

    /** The text at [key]: the server's, else the jar's. A key in neither (a bug the tests catch) reads as itself. */
    fun raw(key: String): String = server.getString(key) ?: bundled.getString(key) ?: key

    /** [key]'s text with [placeholders] filled in. Values are Components or anything else as unparsed text. */
    fun parse(key: String, vararg placeholders: Pair<String, Any?>): Component =
        mm.deserialize(raw(key), resolver(*placeholders))

    /** Plain text (tags dropped), for places that can't show formatting (Bedrock form buttons, item names). */
    fun plain(key: String, vararg placeholders: Pair<String, Any?>): String =
        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(parse(key, *placeholders))

    fun resolver(vararg placeholders: Pair<String, Any?>): TagResolver = TagResolver.resolver(placeholders.map { (name, value) ->
        if (value is Component) Placeholder.component(name, value) else Placeholder.unparsed(name, value?.toString() ?: "")
    })

    /**
     * The colour a reply at [key] gets: red for a problem, green for something done, from the wording of the
     * jar's text, so a server that rewords or translates a line keeps its colour.
     */
    fun tone(key: String): Msg.Tone = Msg.toneOf(bundled.getString(key) ?: "")
}

/** Short for [Texts.plain]: a messages.yml text as plain words, for menus and forms that colour it themselves. */
internal fun t(key: String, vararg placeholders: Pair<String, Any?>): String = Texts.plain(key, *placeholders)

/** "on" or "off" from messages.yml (`admin.on`, `admin.off`). */
internal fun onOffText(on: Boolean): String = Texts.plain(if (on) "admin.on" else "admin.off")
