package dev.femmobs

import org.bukkit.Material
import java.util.ArrayDeque
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The generated instances (2.5.0) can be walked through: every room, cell, spawn spot and the exit are reachable. */
class InstanceGeneratorTest {
    private val palette = InstancePalette(
        floor = Palette(listOf(Material.STONE to 1)),
        wall = Palette(listOf(Material.STONE_BRICKS to 2, Material.CRACKED_STONE_BRICKS to 1)),
        ceiling = Palette(listOf(Material.DEEPSLATE to 1)),
        accent = Material.GOLD_BLOCK,
        light = Material.GLOWSTONE,
    )

    /** Spots a player can stand on: air at y 0 and 1 with a solid block below. */
    private fun standable(layout: InstanceLayout): Set<Pair<Int, Int>> {
        val result = HashSet<Pair<Int, Int>>()
        val b = layout.bounds
        for (x in b.minX..b.maxX) for (z in b.minZ..b.maxZ) {
            val feet = layout.blocks[Pos(x, 0, z)]
            val head = layout.blocks[Pos(x, 1, z)]
            val below = layout.blocks[Pos(x, -1, z)]
            // Decorations count as in the way (some, like pots and walls, are).
            val decorated = Pos(x, 0, z) in layout.details || Pos(x, 1, z) in layout.details
            if ((feet == null || feet == Material.AIR) && (head == null || head == Material.AIR) && below != null && below != Material.AIR && !decorated) result += x to z
        }
        return result
    }

    private fun reachable(layout: InstanceLayout): Set<Pair<Int, Int>> {
        val open = standable(layout)
        val seen = HashSet<Pair<Int, Int>>()
        val queue = ArrayDeque<Pair<Int, Int>>()
        val start = layout.start.x to layout.start.z
        assertTrue(start in open, "the start isn't a place to stand")
        queue += start; seen += start
        while (queue.isNotEmpty()) {
            val (x, z) = queue.poll()
            for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                val next = x + dx to z + dz
                if (next in open && seen.add(next)) queue += next
            }
        }
        return seen
    }

    @Test
    fun `every maze cell, spawn spot and the exit can be reached`() {
        repeat(20) { seed ->
            // Decor on every spot it may go, so this also checks that decorations never close a path.
            val decor = DungeonDecor(decor = listOf("minecraft:decorated_pot" to 1), decorChance = 100,
                wall = listOf("minecraft:vine" to 1), wallChance = 100)
            val layout = InstanceGenerator.maze(12, 9, 3, 4, roof = true, chestChance = 50, palette = palette, random = Random(seed), decor = decor)
            assertTrue(layout.details.isNotEmpty(), "seed $seed: no decorations")
            val reach = reachable(layout)
            layout.paths.forEach { assertTrue((it.x to it.z) in reach, "seed $seed: cell at $it is cut off") }
            layout.spawns.forEach { assertTrue((it.x to it.z) in reach, "seed $seed: spawn $it is cut off") }
            val exit = layout.exit!!
            assertTrue(reach.any { (x, z) -> x in exit.minX..exit.maxX && z in exit.minZ..exit.maxZ }, "seed $seed: the exit can't be reached")
            assertEquals(12 * 9, layout.paths.size)
            // Vines face the wall they hang on.
            layout.details.filterValues { it.startsWith("minecraft:vine") }.forEach { (p, v) ->
                val side = Regex("(north|south|east|west)=true").find(v)!!.groupValues[1]
                val wall = when (side) { "north" -> Pos(p.x, p.y, p.z - 1); "south" -> Pos(p.x, p.y, p.z + 1); "west" -> Pos(p.x - 1, p.y, p.z); else -> Pos(p.x + 1, p.y, p.z) }
                val block = layout.blocks[wall]
                assertTrue(block != null && block != Material.AIR, "seed $seed: vine at $p faces $side but there's no wall there")
            }
        }
    }

    @Test
    fun `the biggest bundled maze (Endless Labyrinth, 35 x 35) is whole and not too many blocks`() {
        val layout = InstanceGenerator.maze(35, 35, 3, 4, roof = true, chestChance = 28, palette = palette, random = Random(7))
        val reach = reachable(layout)
        layout.paths.forEach { assertTrue((it.x to it.z) in reach, "cell at $it is cut off") }
        val exit = layout.exit!!
        assertTrue(reach.any { (x, z) -> x in exit.minX..exit.maxX && z in exit.minZ..exit.maxZ }, "the exit can't be reached")
        assertEquals(35 * 35, layout.paths.size)
        // All placed in one tick when the run starts: keep it within what a server does in a moment.
        assertTrue(layout.blocks.size < 150_000, "${layout.blocks.size} blocks")
        println("Endless Labyrinth: ${layout.blocks.size} blocks, ${layout.bounds}")
    }

    @Test
    fun `a decoration gets its face added to its block states`() {
        assertEquals("minecraft:vine[north=true]", DungeonDecor.onFace("minecraft:vine", "north"))
        assertEquals("minecraft:glow_lichen[waterlogged=false,east=true]", DungeonDecor.onFace("minecraft:glow_lichen[waterlogged=false]", "east"))
    }

    @Test
    fun `every dungeon room can be reached and the boss room is last`() {
        repeat(20) { seed ->
            val layout = InstanceGenerator.dungeon(8, 11, 15, 6, chestChance = 50, palette = palette, random = Random(seed))
            assertEquals(8, layout.rooms.size, "seed $seed")
            val reach = reachable(layout)
            layout.rooms.forEach { room ->
                assertTrue(reach.any { (x, z) -> x in room.area.minX..room.area.maxX && z in room.area.minZ..room.area.maxZ }, "seed $seed: room ${room.index} is cut off")
            }
            // The boss stands on a raised platform: something next to it can be walked to.
            assertEquals(1, layout.boss.y, "seed $seed: the boss isn't on its platform")
            assertTrue(reach.any { (x, z) -> Math.abs(x - layout.boss.x) <= 3 && Math.abs(z - layout.boss.z) <= 3 }, "seed $seed: the boss platform is cut off")
            // The boss room is the biggest room.
            val bossRoom = layout.rooms.last().area
            assertTrue(layout.rooms.dropLast(1).all { (it.area.maxX - it.area.minX + 1) * (it.area.maxZ - it.area.minZ + 1) < (bossRoom.maxX - bossRoom.minX + 1) * (bossRoom.maxZ - bossRoom.minZ + 1) }, "seed $seed: the boss room isn't the biggest")
            val last = layout.rooms.last().area
            assertTrue(layout.boss.x in last.minX..last.maxX && layout.boss.z in last.minZ..last.maxZ, "seed $seed: the boss isn't in the last room")
            layout.spawns.forEach { assertTrue((it.x to it.z) in reach, "seed $seed: spawn $it is cut off") }
        }
    }

    @Test
    fun `the arena has a walled floor with spawns along the edge`() {
        val layout = InstanceGenerator.arena(18, 6, 4, palette, Random(1))
        val reach = reachable(layout)
        assertTrue(layout.spawns.isNotEmpty())
        layout.spawns.forEach { assertTrue((it.x to it.z) in reach, "spawn $it is cut off") }
        layout.chests.forEach { assertTrue((it.x to it.z) in reach, "chest $it is cut off") }
        // Nothing outside the wall can be walked to.
        assertTrue(reach.all { (x, z) -> x * x + z * z <= 18 * 18 })
    }
}
