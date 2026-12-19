package dev.femmobs

import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.util.logging.Logger

/**
 * Something in the settings or the content names a mob or event that doesn't exist (a server that removed some
 * bundled content, or a typo). Loaders throw this instead of a plain error so the caller can skip just that one thing
 * with a warning, instead of failing the whole load.
 */
class MissingContent(message: String) : IllegalArgumentException(message)

/**
 * A content folder (`mobs/`, `events/`): every `.yml` file in it, sub-folders included, is loaded and merged by id.
 *
 * - **First start** (no folder yet): the bundled files are written once.
 * - **The folder exists** (even empty): it's used exactly as it is. FemMobs never adds bundled content back, so a
 *   server can delete or replace all of it (a skyblock with its own mobs, say) and keep it that way through updates.
 *
 * Content changes that config upgrades make go through [edit], which finds the file an id is in.
 */
class ContentFolder(private val plugin: JavaPlugin, val name: String, val bundledFiles: List<String>, private val lowercaseIds: Boolean) {
    val dir: File get() = File(plugin.dataFolder, name)
    private val logger: Logger get() = plugin.logger

    /** One entry, and the file (relative to the folder) it came from. */
    class Entry(val id: String, val section: ConfigurationSection, val file: String)

    /** Writes the bundled files if the folder doesn't exist yet. True if it did. */
    fun createIfMissing(): Boolean {
        if (dir.exists()) return false
        dir.mkdirs()
        bundledFiles.forEach { plugin.saveResource("$name/$it", false) }
        logger.info("Created $name/ with the bundled ${bundledFiles.joinToString(", ")}.")
        return true
    }

    /** The folder's `.yml` files, in a stable order (by path). */
    fun files(): List<File> =
        if (!dir.isDirectory) emptyList()
        else dir.walkTopDown().filter { it.isFile && it.extension.equals("yml", true) }.sortedBy { it.relativeTo(dir).invariantSeparatorsPath }.toList()

    /**
     * Every entry by id, in file order. A broken file fails the load (like a broken config.yml); an id that's already
     * taken by an earlier file is skipped with a warning.
     */
    fun load(): LinkedHashMap<String, Entry> {
        val result = LinkedHashMap<String, Entry>()
        for (file in files()) {
            val relative = file.relativeTo(dir).invariantSeparatorsPath
            val yaml = YamlConfiguration()
            try { yaml.load(file) } catch (e: InvalidConfigurationException) {
                throw IllegalArgumentException("$name/$relative isn't valid YAML: ${e.message?.lineSequence()?.firstOrNull()}")
            }
            for (rawId in yaml.getKeys(false)) {
                val id = if (lowercaseIds) rawId.lowercase() else rawId
                val section = yaml.getConfigurationSection(rawId)
                    ?: throw IllegalArgumentException("$name/$relative: '$rawId' must be a section (its options indented below it)")
                val taken = result[id]
                if (taken != null) { logger.warning("$name/$relative: '$rawId' is already in $name/${taken.file}, skipped"); continue }
                result[id] = Entry(id, section, relative)
            }
        }
        return result
    }

    /** The bundled content, merged (what a first start writes), for config upgrades to compare against. */
    fun bundled(): YamlConfiguration {
        val merged = YamlConfiguration()
        for (file in bundledFiles) {
            val yaml = YamlConfiguration()
            plugin.getResource("$name/$file")?.bufferedReader()?.use { yaml.load(it) } ?: continue
            yaml.getKeys(false).forEach { id -> yaml.getConfigurationSection(id)?.let { copySection(it, merged.createSection(id)) } }
        }
        return merged
    }

    /**
     * For config upgrades: runs [change] on [id]'s section in whichever file holds it, and saves that file if
     * [change] returns true. False when no file has [id] (deleted or never added: nothing is put back).
     */
    fun edit(id: String, change: (ConfigurationSection) -> Boolean): Boolean {
        for (file in files()) {
            val yaml = YamlConfiguration.loadConfiguration(file)
            val key = yaml.getKeys(false).firstOrNull { if (lowercaseIds) it.equals(id, true) else it == id } ?: continue
            val section = yaml.getConfigurationSection(key) ?: return false
            if (!change(section)) return false
            yaml.save(file)
            return true
        }
        return false
    }

    /**
     * Moves [from] (the old `mobs:` or `events:` section of config.yml) into this folder: each id goes to the bundled
     * file it ships in, anything else to `custom.yml`. Ids the folder already has are kept and the old copy skipped.
     * Comments come along. Returns how many were moved.
     */
    fun importFrom(from: ConfigurationSection): Int {
        dir.mkdirs()
        val bundledHome = HashMap<String, String>()
        for (file in bundledFiles) {
            val yaml = YamlConfiguration()
            plugin.getResource("$name/$file")?.bufferedReader()?.use { yaml.load(it) } ?: continue
            yaml.getKeys(false).forEach { bundledHome[it.lowercase()] = file }
        }
        val existing = load().keys.map { it.lowercase() }.toSet()
        val targets = LinkedHashMap<String, YamlConfiguration>()
        var moved = 0
        // A bundled file whose mobs are all still exactly as shipped is copied as it is, so it keeps its compact
        // one-line rows and layout (saving through Bukkit would write every row out in full).
        val verbatim = bundledFiles.filter { file ->
            if (File(dir, file).exists()) return@filter false
            val bundled = YamlConfiguration()
            plugin.getResource("$name/$file")?.bufferedReader()?.use { bundled.load(it) } ?: return@filter false
            val ids = bundled.getKeys(false)
            val theirs = from.getKeys(false).filter { bundledHome[it.lowercase()] == file }
            theirs.toSet() == ids && ids.none { it.lowercase() in existing } && ids.all { id -> sameValues(from.getConfigurationSection(id), bundled.getConfigurationSection(id)) }
        }.toSet()
        verbatim.forEach { plugin.saveResource("$name/$it", false) }
        for (id in from.getKeys(false)) {
            val section = from.getConfigurationSection(id) ?: continue
            if (id.lowercase() in existing) { logger.warning("$name/ already has '$id'; the copy in config.yml was left out"); continue }
            val fileName = bundledHome[id.lowercase()] ?: "custom.yml"
            if (fileName in verbatim) { moved++; continue }
            val yaml = targets.getOrPut(fileName) {
                val file = File(dir, fileName)
                if (file.exists()) YamlConfiguration.loadConfiguration(file)
                else YamlConfiguration().also { y -> bundledHeader(fileName)?.let { y.options().setHeader(it) } }
            }
            copySection(section, yaml.createSection(id))
            from.getComments(id).takeIf { it.isNotEmpty() }?.let { yaml.setComments(id, it) }
            moved++
        }
        targets.forEach { (fileName, yaml) -> yaml.save(File(dir, fileName)) }
        return moved
    }

    /** Same keys and values (comments aside). */
    private fun sameValues(a: ConfigurationSection?, b: ConfigurationSection?): Boolean {
        if (a == null || b == null) return false
        fun leaves(s: ConfigurationSection) = s.getValues(true).filterValues { it !is ConfigurationSection }
        return leaves(a) == leaves(b)
    }

    /** The comment block at the top of a bundled file (or of the first one, for custom.yml). */
    private fun bundledHeader(fileName: String): List<String>? {
        val source = if (fileName in bundledFiles) fileName else bundledFiles.firstOrNull() ?: return null
        val text = plugin.getResource("$name/$source")?.bufferedReader()?.use { it.readText() } ?: return null
        return text.lineSequence().takeWhile { it.startsWith("#") }.map { it.removePrefix("#").removePrefix(" ") }.toList().ifEmpty { null }
    }

    companion object {
        /** Copies values and their comments, so upgraded files keep the same notes as new ones. */
        fun copySection(from: ConfigurationSection, to: ConfigurationSection) {
            from.getKeys(false).forEach { key ->
                when (val value = from.get(key)) {
                    is ConfigurationSection -> copySection(value, to.createSection(key))
                    else -> to.set(key, value)
                }
                from.getComments(key).takeIf { it.isNotEmpty() }?.let { to.setComments(key, it) }
                from.getInlineComments(key).takeIf { it.isNotEmpty() }?.let { to.setInlineComments(key, it) }
            }
        }
    }
}
