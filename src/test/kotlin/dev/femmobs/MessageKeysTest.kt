package dev.femmobs

import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every messages.yml key the code names must be in the bundled messages.yml, so a typo shows up here and not as a
 * raw key in someone's chat. A key is the first argument of a text helper ([Texts.parse], [Msg.text], reply, ...),
 * which is always a string literal like "admin.reload.done".
 */
class MessageKeysTest {
    private val messages = YamlConfiguration().apply { load(File("src/main/resources/messages.yml")) }
    /** Staff texts are named in many ways (a list of command to key, a ternary): every "admin.x" literal counts. */
    private val adminLiteral = Regex("\"(admin(?:\\.[a-z0-9-]+)+)\"")
    /** Msg.commandText("/syntax", "key"): the key is the second argument. */
    private val commandLiteral = Regex("commandText\\(\\s*\"[^\"]*\",\\s*\"([a-z][a-z0-9-]*(?:\\.[a-z0-9-]+)+)\"")
    private val literal = Regex("\\b(?:reply|text|detailText|commandText|parse|plain|raw|tellText|t|tone|isOff)\\(\\s*\"([a-z][a-z0-9-]*(?:\\.[a-z0-9-]+)+)\"")

    @Test
    fun `every key the code uses is in the bundled messages yml`() {
        val missing = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().withIndex().flatMap { (i, line) ->
                (literal.findAll(line) + adminLiteral.findAll(line) + commandLiteral.findAll(line)).map { it.groupValues[1] }
                    .filter { !messages.isString(it) }
                    .map { "${file.name}:${i + 1} $it" }
            }
        }.toList()
        assertTrue(missing.isEmpty(), "Keys missing from messages.yml:\n" + missing.joinToString("\n"))
    }
}

/** Moving the words into messages.yml must not change what staff and players read. */
class MessageTextTest {
    init { Texts.useForTests(YamlConfiguration().apply { load(File("src/main/resources/messages.yml")) }) }

    @Test
    fun `texts read exactly like the old hardcoded lines`() {
        kotlin.test.assertEquals("FemMobs reloaded: 27 mob profiles, 12 events, 2 traders, 19 NPCs, 4 dialogs, messages.yml. Stopped 1 running event(s) first.",
            Texts.plain("admin.reload.done", "mobs" to 27, "events" to 12, "traders" to 2, "npcs" to 19, "dialogs" to 4,
                "stopped" to Texts.parse("admin.reload.stopped-events", "count" to 1)))
        kotlin.test.assertEquals("A trader named 'bob' already exists. Use /villager edit bob.", Texts.plain("admin.traders.exists", "trader" to "bob"))
        kotlin.test.assertEquals("Close mobs of the same kind merge\ninto one (\"x5 Zombie\"). Never event mobs.", t("admin.menu.world.stacking-about"))
        kotlin.test.assertEquals("  ❤ 120/300", Texts.plain("boss-bar-health", "health" to 120, "max" to 300))
        kotlin.test.assertEquals("on", onOffText(true))
        kotlin.test.assertEquals("FemMobs • Events (1/2)", t("admin.menu.sub-title", "title" to "Events") + t("admin.menu.page", "page" to 1, "pages" to 2))
        kotlin.test.assertEquals("Hard invasion · Idle", t("admin.bedrock.event-idle", "kind" to t("admin.menu.event.invasion", "difficulty" to "Hard")))
        kotlin.test.assertEquals("━━━ Trader 'bob' ━━━ ", t("admin.traders.header", "trader" to "bob"))
        kotlin.test.assertEquals("Editing trade #1. Hold an item and click [Use hand].", t("admin.traders.editing", "number" to 1, "button" to "[Use hand]"))
        kotlin.test.assertEquals("10 minutes", EventFeature.humanTime(600))
        kotlin.test.assertEquals("1 second", EventFeature.humanTime(1))
        kotlin.test.assertEquals("2 min 5 s", EventFeature.humanTime(125))
        kotlin.test.assertEquals("4x Emerald, 3 XP levels",
            listOf("give <p> minecraft:emerald 4", "xp add <p> 3 levels").mapNotNull(RewardCommands::describe).joinToString(", "))
    }

    @Test
    fun `a text set to nothing is off`() {
        val yaml = YamlConfiguration().apply { load(File("src/main/resources/messages.yml")); set("stacking.rename-refused", "") }
        Texts.useForTests(yaml)
        try { kotlin.test.assertTrue(Texts.isOff("stacking.rename-refused")); kotlin.test.assertFalse(Texts.isOff("stacking.name")) }
        finally { Texts.useForTests(YamlConfiguration().apply { load(File("src/main/resources/messages.yml")) }) }
    }

    @Test
    fun `values are never read as tags`() {
        kotlin.test.assertEquals("Unknown NPC '<red>x'.", Texts.plain("admin.npcs.unknown", "npc" to "<red>x"))
    }

    @Test
    fun `replies keep the colour their wording gives`() {
        kotlin.test.assertEquals(Msg.Tone.SUCCESS, Texts.tone("admin.reload.done"))
        kotlin.test.assertEquals(Msg.Tone.ERROR, Texts.tone("admin.events.already-running"))
        kotlin.test.assertEquals(Msg.Tone.ERROR, Texts.tone("admin.npcs.unknown"))
    }

    @Test
    fun `every staff text renders`() {
        val yaml = YamlConfiguration().apply { load(File("src/main/resources/messages.yml")) }
        yaml.getKeys(true).filter { yaml.isString(it) }.forEach { key -> Texts.plain(key) }
    }
}

class TuningTest {
    @Test
    fun `the bundled advanced section matches the built-in defaults`() {
        val config = YamlConfiguration().apply { load(File("src/main/resources/config.yml")) }
        val defaults = Tuning()
        Tuning.load(config.getConfigurationSection("advanced"))
        kotlin.test.assertEquals(defaults.eventDefaultRadius, Tuning.current.eventDefaultRadius)
        kotlin.test.assertEquals(defaults.bossLootRange, Tuning.current.bossLootRange)
        kotlin.test.assertEquals(defaults.npcViewDistance, Tuning.current.npcViewDistance)
        kotlin.test.assertEquals(defaults.traderApplyRange, Tuning.current.traderApplyRange)
        kotlin.test.assertEquals(defaults.stackingSweepLimit, Tuning.current.stackingSweepLimit)
        Tuning.load(null)
        kotlin.test.assertEquals(defaults.structureLeash, Tuning.current.structureLeash)
    }
}
