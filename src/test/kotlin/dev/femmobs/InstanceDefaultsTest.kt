package dev.femmobs

import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The bundled instances.yml: the 7 scheduled boss arenas are on (no Pit, no Dreadbound arena); dungeons and mazes come
 * switched off until a server turns them on.
 */
class InstanceDefaultsTest {
    private val yaml = YamlConfiguration().apply { load(File("src/main/resources/instances.yml")) }
    private val types = yaml.getConfigurationSection("types")!!.let { s -> s.getKeys(false).associateWith { s.getConfigurationSection(it)!! } }

    @Test
    fun `only the seven boss arenas are on`() {
        val byKind = types.entries.groupBy({ it.value.getString("kind") }, { it.key to it.value.getBoolean("enabled", true) })
        assertEquals(8, byKind["dungeon"]?.size)
        assertEquals(3, byKind["maze"]?.size)
        assertTrue(byKind.getValue("dungeon").none { it.second }, "Dungeons switched on: ${byKind["dungeon"]}")
        assertTrue(byKind.getValue("maze").none { it.second }, "Mazes switched on: ${byKind["maze"]}")
        val on = byKind.getValue("arena").filter { it.second }.map { it.first }.toSet()
        assertEquals(setOf("champion_arena", "molten_arena", "cosmic_arena", "reaper_arena", "frost_arena", "storm_arena", "venom_arena"), on)
        assertEquals(on, byKind.getValue("arena").map { it.first }.toSet(), "Arena types besides the seven boss arenas (no Pit)")
        assertTrue(types.values.none { it.getStringList("pool").isNotEmpty() }, "A bundled type rolls a pool")
        assertTrue(types.filterKeys { it.endsWith("_arena") }.values.all { it.getConfigurationSection("rewards.boss.with") != null }, "A boss arena without boss.with")
    }

    @Test
    fun `every scheduled boss arena is switched on`() {
        val config = YamlConfiguration().apply { load(File("src/main/resources/config.yml")) }
        val scheduled = config.getConfigurationSection("event-schedule.boss-arenas.arenas")!!.getKeys(false)
        scheduled.forEach { assertTrue(types[it]!!.getBoolean("enabled", true), "$it is scheduled but switched off") }
    }

    @Test
    fun `the scheduled boss arenas only name arena types`() {
        val config = YamlConfiguration().apply { load(File("src/main/resources/config.yml")) }
        val scheduled = config.getConfigurationSection("event-schedule.boss-arenas.arenas")?.getKeys(false).orEmpty()
        assertTrue(scheduled.isNotEmpty(), "event-schedule.boss-arenas.arenas is empty")
        scheduled.forEach { assertEquals("arena", types[it]?.getString("kind"), "$it in event-schedule.boss-arenas.arenas") }
    }
}
