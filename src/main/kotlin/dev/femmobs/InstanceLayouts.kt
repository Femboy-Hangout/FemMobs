package dev.femmobs

import org.bukkit.Material
import java.util.ArrayDeque
import kotlin.random.Random

/** A block position relative to an instance's origin. */
data class Pos(val x: Int, val y: Int, val z: Int)

/** An axis-aligned box of block positions (inclusive), relative to the origin. */
data class Box(val minX: Int, val minY: Int, val minZ: Int, val maxX: Int, val maxY: Int, val maxZ: Int) {
    fun contains(x: Double, y: Double, z: Double): Boolean =
        x >= minX && x < maxX + 1 && y >= minY && y < maxY + 1 && z >= minZ && z < maxZ + 1
}

/** Weighted block choice, e.g. stone bricks with some cracked and mossy ones mixed in. */
class Palette(private val blocks: List<Pair<Material, Int>>) {
    init { require(blocks.isNotEmpty()) { "a palette needs at least one block" } }
    fun pick(random: Random): Material {
        if (blocks.size == 1) return blocks[0].first
        var roll = random.nextInt(blocks.sumOf { it.second })
        for ((material, weight) in blocks) { roll -= weight; if (roll < 0) return material }
        return blocks.last().first
    }
}

class InstancePalette(
    val floor: Palette,
    val wall: Palette,
    val ceiling: Palette,
    val accent: Material,
    val light: Material,
    /** Columns in the walls and pillars in the rooms (dungeons). */
    val pillar: Palette = wall,
    /** The bottom row of the walls, or null for plain walls (dungeons). */
    val trim: Material? = null,
)

/**
 * A dungeon's decorations, as block data strings (e.g. `minecraft:candle[candles=3,lit=true]`) so they can have
 * states. [decor] goes on the floor along the walls (chance [decorChance] percent per spot); [hanging] hangs on a
 * chain from the ceiling (chance [hangingChance] percent per spot, at most one per 3x3).
 */
class DungeonDecor(
    val decor: List<Pair<String, Int>> = emptyList(),
    val decorChance: Int = 0,
    val hanging: String? = null,
    val hangingChance: Int = 0,
    /** What [hanging] hangs from. */
    val chain: String = "minecraft:iron_chain[axis=y]",
    /** Mazes: blocks that grow on wall faces (vine, glow_lichen: anything with north/south/east/west faces). */
    val wall: List<Pair<String, Int>> = emptyList(),
    /** Percent per spot along a wall that gets a column of [wall] hanging down from the top. */
    val wallChance: Int = 0,
) {
    fun pickDecor(random: Random): String? = pick(decor, random)
    fun pickWall(random: Random): String? = pick(wall, random)

    private fun pick(list: List<Pair<String, Int>>, random: Random): String? {
        if (list.isEmpty()) return null
        var roll = random.nextInt(list.sumOf { it.second })
        for ((block, weight) in list) { roll -= weight; if (roll < 0) return block }
        return list.last().first
    }

    companion object {
        /** [block] (block data, maybe with states) attached to the face on its [side] (north, south, east, west). */
        fun onFace(block: String, side: String): String =
            if (block.endsWith("]")) block.dropLast(1) + (if (block.endsWith("[]")) "" else ",") + "$side=true]" else "$block[$side=true]"
    }
}

/** A room of a dungeon: mobs for it spawn on [spawns] (when a player first walks into [area], if progressive). */
class Room(val index: Int, val area: Box, val spawns: List<Pos>, val distance: Int)

/**
 * What a generator made: the blocks to place, where players arrive, where mobs may spawn, where chests go and
 * where the boss stands. All positions are relative to the origin; y 0 is the floor players stand on.
 */
class InstanceLayout(
    val blocks: Map<Pos, Material>,
    val start: Pos,
    /** Free floor spots for mobs, never right at the start. */
    val spawns: List<Pos>,
    val chests: List<Pos>,
    val boss: Pos,
    /** Dungeon rooms in the order they were made (room 0 is the start room, the last is the boss room). */
    val rooms: List<Room> = emptyList(),
    /** The maze exit: reaching it clears the maze (or wakes its boss). */
    val exit: Box? = null,
    /** Maze cells as floor spots, for spawning near players. */
    val paths: List<Pos> = emptyList(),
    /** Blocks with states (decorations), placed after [blocks]: position -> block data string. */
    val details: Map<Pos, String> = emptyMap(),
) {
    val bounds: Box by lazy {
        Box(blocks.keys.minOf { it.x }, blocks.keys.minOf { it.y }, blocks.keys.minOf { it.z },
            blocks.keys.maxOf { it.x }, blocks.keys.maxOf { it.y }, blocks.keys.maxOf { it.z })
    }
}

/** Pure layout generators (no Bukkit world access), so they're easy to reason about and test. */
object InstanceGenerator {
    private class Builder(private val random: Random) {
        val blocks = HashMap<Pos, Material>()
        val details = HashMap<Pos, String>()
        fun set(x: Int, y: Int, z: Int, material: Material) { blocks[Pos(x, y, z)] = material }
        fun set(x: Int, y: Int, z: Int, palette: Palette) { blocks[Pos(x, y, z)] = palette.pick(random) }
        fun fill(box: Box, palette: Palette) {
            for (x in box.minX..box.maxX) for (y in box.minY..box.maxY) for (z in box.minZ..box.maxZ) set(x, y, z, palette)
        }
        fun clear(box: Box) {
            for (x in box.minX..box.maxX) for (y in box.minY..box.maxY) for (z in box.minZ..box.maxZ) blocks[Pos(x, y, z)] = Material.AIR
        }
    }

    /**
     * A round arena: floor of [radius], a ring wall [wallHeight] high with lights in it, a barrier dome above the
     * wall so nobody climbs or pearls out, and a few pillars for cover. Mobs spawn along the edge.
     */
    fun arena(radius: Int, wallHeight: Int, pillars: Int, palette: InstancePalette, random: Random, decor: DungeonDecor = DungeonDecor()): InstanceLayout {
        val b = Builder(random)
        val r2 = radius * radius
        val outer = (radius + 1) * (radius + 1)
        val spawns = ArrayList<Pos>()
        for (x in -radius - 1..radius + 1) for (z in -radius - 1..radius + 1) {
            val d = x * x + z * z
            if (d <= outer) b.set(x, -1, z, palette.floor)
            if (d in (r2 + 1)..outer) {
                for (y in 0 until wallHeight) {
                    b.set(x, y, z, when {
                        y == wallHeight / 2 && (x + z) % 4 == 0 -> palette.light
                        (x + z) % 5 == 0 -> palette.pillar.pick(random)
                        y == 0 && palette.trim != null -> palette.trim
                        else -> palette.wall.pick(random)
                    })
                }
                // Invisible walls above, up to the build height of a run, so the fight stays inside.
                for (y in wallHeight until wallHeight + 12) b.set(x, y, z, Material.BARRIER)
            }
            if (d <= outer) b.set(x, wallHeight + 12, z, Material.BARRIER)
            if (d <= r2 && d >= (radius * 0.6).toInt().let { it * it } && d <= ((radius - 2) * (radius - 2))) spawns += Pos(x, 0, z)
        }
        // The floor: eight spokes from the centre to an outer ring, an accent ring halfway, a lit centre.
        val edgeRing = radius - 3
        for (x in -radius..radius) for (z in -radius..radius) {
            val d = x * x + z * z
            val dist = Math.sqrt(d.toDouble())
            val half = (radius / 2) * (radius / 2)
            when {
                d == 0 -> b.set(x, -1, z, palette.light)
                d <= 2 || d in (half - radius / 2)..(half + radius / 2) -> b.set(x, -1, z, palette.accent)
                dist in (edgeRing - 0.5)..(edgeRing + 0.5) -> b.set(x, -1, z, palette.trim ?: palette.accent)
                dist in 3.0..(edgeRing - 1.0) && (x == 0 || z == 0 || Math.abs(x) == Math.abs(z)) -> b.set(x, -1, z, palette.pillar)
            }
        }
        // Battlements on the wall (every other block along it), some with a light in them.
        for (x in -radius - 1..radius + 1) for (z in -radius - 1..radius + 1) {
            val d = x * x + z * z
            if (d !in (r2 + 1)..outer) continue
            val step = Math.floorMod((Math.round((Math.atan2(z.toDouble(), x.toDouble()) + Math.PI) * (radius + 1))).toInt(), 2)
            if (step == 0) b.set(x, wallHeight, z, if (Math.floorMod(x * 7 + z * 13, 9) == 0) palette.light else palette.pillar.pick(random))
        }
        // Stands around the outside, rising above the wall in steps, so it looks like a colosseum from inside.
        val tiers = 4
        for (x in -radius - 2 * tiers - 2..radius + 2 * tiers + 2) for (z in -radius - 2 * tiers - 2..radius + 2 * tiers + 2) {
            val dist = Math.sqrt((x * x + z * z).toDouble())
            val tier = ((dist - radius - 2) / 2).toInt()
            if (dist < radius + 2 || tier !in 0 until tiers) continue
            val top = wallHeight + 1 + tier * 2
            for (y in top - 3..top) b.set(x, y, z, if (y == top && Math.floorMod(x * 3 + z * 5, 11) == 0) palette.light
                else if (y == top - 1) palette.trim ?: palette.wall.pick(random) else palette.wall.pick(random))
            // A few themed things sitting on the stands.
            if (Pos(x, top + 1, z) !in b.blocks && random.nextInt(100) < decor.decorChance / 2) decor.pickDecor(random)?.let { b.details[Pos(x, top + 1, z)] = it }
        }
        // Wall sconces: a bracket sticking out of the wall near the top with the theme's lantern hanging under it.
        decor.hanging?.let { hanging ->
            val count = (radius * 2 / 3).coerceAtLeast(6)
            repeat(count) { i ->
                val angle = Math.PI * 2 * i / count
                val sx = Math.round(Math.cos(angle) * (radius - 1)).toInt()
                val sz = Math.round(Math.sin(angle) * (radius - 1)).toInt()
                if (sx * sx + sz * sz > r2) return@repeat
                b.set(sx, wallHeight - 1, sz, palette.pillar)
                b.details[Pos(sx, wallHeight - 2, sz)] = hanging
            }
        }
        val pillarSpots = HashSet<Pos>()
        repeat(pillars) { i ->
            val angle = Math.PI * 2 * i / pillars.coerceAtLeast(1) + Math.PI / pillars.coerceAtLeast(1)
            val px = (Math.cos(angle) * radius * 0.45).toInt()
            val pz = (Math.sin(angle) * radius * 0.45).toInt()
            // A 2x2 pillar with a trim base, an overhanging capital and lanterns hanging from its corners.
            for (dx in 0..1) for (dz in 0..1) {
                for (y in 0 until 5) b.set(px + dx, y, pz + dz, if (y == 0) palette.trim ?: palette.pillar.pick(random) else palette.pillar.pick(random))
                pillarSpots += Pos(px + dx, 0, pz + dz)
            }
            for (dx in -1..2) for (dz in -1..2) b.set(px + dx, 5, pz + dz, if (dx in 0..1 && dz in 0..1) palette.light else palette.trim ?: palette.accent)
            decor.hanging?.let { hanging -> for ((dx, dz) in listOf(-1 to -1, 2 to -1, -1 to 2, 2 to 2)) b.details[Pos(px + dx, 4, pz + dz)] = hanging }
        }
        // Themed decorations along the foot of the wall.
        val used = HashSet<Pos>(pillarSpots)
        for (x in -radius..radius) for (z in -radius..radius) {
            val d = x * x + z * z
            if (d > r2 || d < (radius - 1) * (radius - 1) || Math.abs(x) <= 1 || Math.abs(z) <= 1) continue
            if (random.nextInt(100) >= decor.decorChance) continue
            decor.pickDecor(random)?.let { b.details[Pos(x, 0, z)] = it; used += Pos(x, 0, z) }
        }
        val freeSpawns = spawns.filter { it !in used }
        val chests = listOf(Pos(-1, 0, 0), Pos(1, 0, 0), Pos(0, 0, -1), Pos(0, 0, 1))
        return InstanceLayout(b.blocks, Pos(0, 0, 0), freeSpawns, chests, Pos(0, 0, radius / 2))
    }

    /** Room shapes, with how often each comes up. */
    private enum class RoomStyle(val weight: Int) { HALL(3), CHAMBER(2), OCTAGON(2), ROUND(2), CROSS(2) }

    private fun pickStyle(random: Random): RoomStyle {
        var roll = random.nextInt(RoomStyle.entries.sumOf { it.weight })
        for (style in RoomStyle.entries) { roll -= style.weight; if (roll < 0) return style }
        return RoomStyle.OCTAGON
    }

    /**
     * A dungeon of [roomCount] rooms on a grid, each joined to the one it grew from by a corridor. Room 0 is the
     * start; the room farthest from it is the boss room (the biggest, taller, with a ring of pillars). Rooms are
     * halls with pillars, octagons, round chambers or crosses, with wall columns, a floor inlay, lights, and
     * [decor] along the walls and hanging from the ceiling. [chestChance] (0-100) puts a chest in other rooms.
     */
    fun dungeon(roomCount: Int, minRoom: Int, maxRoom: Int, height: Int, chestChance: Int, palette: InstancePalette, random: Random,
                decor: DungeonDecor = DungeonDecor()): InstanceLayout {
        val cell = maxRoom + 12 // room plus corridor space between rooms (the boss room is 6 bigger)
        // Grow a tree of grid cells: each new room sits next to a room already placed.
        val cells = LinkedHashMap<Pair<Int, Int>, Int>() // cell -> distance from the start
        val links = ArrayList<Pair<Pair<Int, Int>, Pair<Int, Int>>>()
        cells[0 to 0] = 0
        val dirs = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        var guard = 0
        while (cells.size < roomCount && guard++ < 10_000) {
            // Prefer growing from the newest rooms, so the dungeon is a winding path with side rooms.
            val keys = cells.keys.toList()
            val from = keys[(keys.size - 1 - random.nextInt(minOf(keys.size, 3))).coerceAtLeast(0)]
            val (dx, dz) = dirs[random.nextInt(4)]
            val to = (from.first + dx) to (from.second + dz)
            if (to in cells) continue
            cells[to] = cells[from]!! + 1
            links += from to to
        }
        val farthest = cells.maxByOrNull { it.value }!!.key
        val b = Builder(random)
        // Every room's floor columns, with that room's height: corridors never carve into them.
        val roomHeight = HashMap<Pair<Int, Int>, Int>()
        class Plan(val cell: Pair<Int, Int>, val distance: Int, val cx: Int, val cz: Int, val floor: Set<Pair<Int, Int>>,
                   val height: Int, val pillars: Set<Pair<Int, Int>>, val boss: Boolean)
        val plans = cells.entries.map { (c, distance) ->
            val boss = c == farthest
            val cx = c.first * cell
            val cz = c.second * cell
            val style = if (boss) RoomStyle.ROUND else if (c == 0 to 0) RoomStyle.OCTAGON else pickStyle(random)
            // Half sizes; halls are long and narrow (along a random axis), the boss room is much the biggest.
            var hw = (if (boss) maxRoom + 6 else minRoom + random.nextInt(maxRoom - minRoom + 1)) / 2
            var hl = hw
            if (style == RoomStyle.HALL) {
                val long = maxRoom / 2 + 2
                if (random.nextBoolean()) { hw = long; hl = 3 } else { hw = 3; hl = long }
            }
            val floor = HashSet<Pair<Int, Int>>()
            for (dx in -hw..hw) for (dz in -hl..hl) {
                val inside = when (style) {
                    RoomStyle.HALL, RoomStyle.CHAMBER -> true
                    RoomStyle.OCTAGON -> Math.abs(dx) + Math.abs(dz) <= hw + hl - maxOf(2, minOf(hw, hl) / 2)
                    RoomStyle.ROUND -> dx * dx * hl * hl + dz * dz * hw * hw <= hw * hw * hl * hl + hw * hl
                    RoomStyle.CROSS -> (Math.abs(dz) <= maxOf(2, hl / 3)) || (Math.abs(dx) <= maxOf(2, hw / 3))
                }
                if (inside) floor += (cx + dx) to (cz + dz)
            }
            val h = if (boss) height + 4 else height
            val pillars = HashSet<Pair<Int, Int>>()
            fun pillar(x: Int, z: Int) { if ((x to z) in floor && Math.abs(x - cx) > 1 && Math.abs(z - cz) > 1) pillars += x to z }
            when {
                boss -> for (i in 0 until 8) {
                    val angle = Math.PI * 2 * i / 8 + Math.PI / 8
                    val r = minOf(hw, hl) * 0.65
                    val px = cx + Math.round(Math.cos(angle) * r).toInt()
                    val pz = cz + Math.round(Math.sin(angle) * r).toInt()
                    pillar(px, pz); pillar(px + 1, pz); pillar(px, pz + 1); pillar(px + 1, pz + 1)
                }
                style == RoomStyle.HALL -> {
                    // Two rows of pillars along the long side, leaving a 3-wide aisle down the middle.
                    val long = hw >= hl
                    for (along in -(if (long) hw else hl) + 2..(if (long) hw else hl) - 2 step 3) {
                        if (Math.abs(along) <= 1) continue
                        if (long) { pillar(cx + along, cz - 2); pillar(cx + along, cz + 2) }
                        else { pillar(cx - 2, cz + along); pillar(cx + 2, cz + along) }
                    }
                }
                style == RoomStyle.CHAMBER -> for (sx in listOf(-1, 1)) for (sz in listOf(-1, 1)) {
                    // Four thick pillars, halfway to the corners.
                    val px = cx + sx * maxOf(2, hw / 2); val pz = cz + sz * maxOf(2, hl / 2)
                    pillar(px, pz); pillar(px + sx, pz); pillar(px, pz + sz); pillar(px + sx, pz + sz)
                }
                style == RoomStyle.ROUND && minOf(hw, hl) >= 5 -> for (i in 0 until 4) {
                    val angle = Math.PI / 2 * i + Math.PI / 4
                    pillar(cx + Math.round(Math.cos(angle) * minOf(hw, hl) * 0.55).toInt(), cz + Math.round(Math.sin(angle) * minOf(hw, hl) * 0.55).toInt())
                }
                else -> {}
            }
            floor.forEach { roomHeight[it] = h }
            Plan(c, distance, cx, cz, floor, h, pillars, boss)
        }
        fun inRoom(x: Int, y: Int, z: Int): Boolean = roomHeight[x to z]?.let { y in 0 until it } == true
        fun isFloor(x: Int, z: Int) = (x to z) in roomHeight

        val rooms = ArrayList<Room>()
        val chests = ArrayList<Pos>()
        var bossSpot = Pos(0, 0, 0)
        var bossArea: Box? = null
        val neighbours8 = listOf(-1 to -1, -1 to 0, -1 to 1, 0 to -1, 0 to 1, 1 to -1, 1 to 0, 1 to 1)
        var bossWall: Set<Pair<Int, Int>> = emptySet()
        plans.forEachIndexed { index, plan ->
            val h = plan.height
            // Floor with an inlay (a diamond ring and the centre in the accent block), air, ceiling. The boss room has
            // glowing rings instead, out from a raised platform where the boss stands.
            for ((x, z) in plan.floor) {
                val d = Math.abs(x - plan.cx) + Math.abs(z - plan.cz)
                val ring = Math.round(Math.sqrt(((x - plan.cx) * (x - plan.cx) + (z - plan.cz) * (z - plan.cz)).toDouble())).toInt()
                b.set(x, -1, z, when {
                    plan.boss && (ring == 5 || ring == 8) -> if ((x + z) % 3 == 0) palette.light else palette.accent
                    plan.boss -> palette.floor.pick(random)
                    d == 0 || d == 3 -> palette.accent
                    else -> palette.floor.pick(random)
                })
                for (y in 0 until h) b.blocks[Pos(x, y, z)] = Material.AIR
                b.set(x, h, z, palette.ceiling)
                if (plan.boss && ring <= 2) b.set(x, 0, z, if (ring == 0) palette.light else palette.accent)
            }
            // Walls: every column next to the floor that isn't floor itself. Columns every 3 blocks, trim at the bottom.
            val wallColumns = HashSet<Pair<Int, Int>>()
            for ((x, z) in plan.floor) for ((dx, dz) in neighbours8) {
                val w = (x + dx) to (z + dz)
                if (!isFloor(w.first, w.second)) wallColumns += w
            }
            if (plan.boss) bossWall = wallColumns
            for ((x, z) in wallColumns) {
                val column = (x + z) % 3 == 0
                b.set(x, -1, z, palette.floor)
                for (y in 0 until h) {
                    b.set(x, y, z, when {
                        column -> palette.pillar.pick(random)
                        y == 0 && palette.trim != null -> palette.trim
                        else -> palette.wall.pick(random)
                    })
                }
                b.set(x, h, z, palette.wall)
            }
            // Pillars, with a light in the ceiling above each.
            for ((x, z) in plan.pillars) {
                for (y in 0 until h) b.set(x, y, z, palette.pillar)
                b.set(x, h, z, palette.light)
            }
            // Ceiling lights on a grid, away from the walls.
            for ((x, z) in plan.floor) if ((x - plan.cx) % 4 == 0 && (z - plan.cz) % 4 == 0 && (x to z) !in plan.pillars) b.set(x, h, z, palette.light)
            // The boss room: four braziers (a pillar block with a light on it) around the platform.
            val braziers = HashSet<Pair<Int, Int>>()
            if (plan.boss) for ((sx, sz) in listOf(-1 to -1, 1 to -1, -1 to 1, 1 to 1)) {
                val x = plan.cx + sx * 4; val z = plan.cz + sz * 4
                b.set(x, 0, z, palette.pillar); b.set(x, 1, z, palette.light)
                braziers += x to z
            }
            // Spots along the walls (not in front of a doorway, which is on the room's middle lines).
            val alongWall = plan.floor.filter { (x, z) ->
                (x to z) !in plan.pillars && Math.abs(x - plan.cx) > 2 && Math.abs(z - plan.cz) > 2 &&
                    neighbours8.any { (dx, dz) -> !isFloor(x + dx, z + dz) }
            }.shuffled(random)
            val used = HashSet<Pair<Int, Int>>()
            // The chest (not in the start room; the boss room always has one).
            if (index > 0 && (plan.boss || random.nextInt(100) < chestChance)) alongWall.firstOrNull()?.let { (x, z) -> chests += Pos(x, 0, z); used += x to z }
            for ((x, z) in alongWall) {
                if ((x to z) in used || random.nextInt(100) >= decor.decorChance) continue
                decor.pickDecor(random)?.let { b.details[Pos(x, 0, z)] = it; used += x to z }
            }
            // Hanging lights on chains, at most one per 3x3, never over a pillar.
            if (decor.hanging != null && h >= 5) for ((x, z) in plan.floor) {
                if ((x to z) in plan.pillars || random.nextInt(100) >= decor.hangingChance * (if (plan.boss) 3 else 1)) continue
                if ((x - plan.cx) % 4 == 0 && (z - plan.cz) % 4 == 0) continue // a ceiling light is there
                if (b.details.keys.any { it.y == h - 2 && Math.abs(it.x - x) <= 1 && Math.abs(it.z - z) <= 1 }) continue
                for (y in h - 1 downTo h - (if (plan.boss) 3 else 1)) b.details[Pos(x, y, z)] = decor.chain
                b.details[Pos(x, h - (if (plan.boss) 4 else 2), z)] = decor.hanging
            }
            val minX = plan.floor.minOf { it.first }; val maxX = plan.floor.maxOf { it.first }
            val minZ = plan.floor.minOf { it.second }; val maxZ = plan.floor.maxOf { it.second }
            val area = Box(minX, 0, minZ, maxX, h - 1, maxZ)
            val platform = if (plan.boss) plan.floor.filter { (x, z) -> (x - plan.cx) * (x - plan.cx) + (z - plan.cz) * (z - plan.cz) <= 6 }.toSet() else emptySet()
            val spawns = plan.floor.filter { it !in plan.pillars && it !in used && it !in braziers && it !in platform }.map { Pos(it.first, 0, it.second) }
            rooms += Room(index, area, spawns, plan.distance)
            // The boss stands on its platform, one block up.
            if (plan.boss) { bossSpot = Pos(plan.cx, 1, plan.cz); bossArea = area }
        }
        // Corridors: 3 wide, 3 high, from room centre to room centre, with arches (columns and a lit keystone)
        // every 4 blocks. The shell only fills empty spots, so it never closes another corridor.
        for ((a, c) in links) {
            val ax = a.first * cell; val az = a.second * cell
            val bx = c.first * cell; val bz = c.second * cell
            val alongX = az == bz
            val corridor = if (alongX) Box(minOf(ax, bx), 0, az - 1, maxOf(ax, bx), 2, az + 1) else Box(ax - 1, 0, minOf(az, bz), ax + 1, 2, maxOf(az, bz))
            for (x in corridor.minX - 1..corridor.maxX + 1) for (z in corridor.minZ - 1..corridor.maxZ + 1) for (y in -1..3) {
                if (inRoom(x, y, z)) continue
                val pos = Pos(x, y, z)
                val inside = x in corridor.minX..corridor.maxX && z in corridor.minZ..corridor.maxZ && y in 0..2
                if (inside) { b.blocks[pos] = Material.AIR; b.details.remove(pos); continue }
                if (pos in b.blocks && b.blocks[pos] == Material.AIR) continue
                val arch = (if (alongX) x else z) % 4 == 0
                val replace = pos !in b.blocks || (arch && !isFloor(x, z))
                if (!replace) continue
                b.set(x, y, z, when {
                    y == -1 -> palette.floor.pick(random)
                    y == 3 && arch && (if (alongX) z == az else x == ax) -> palette.light
                    arch -> palette.pillar.pick(random)
                    y == 3 -> palette.ceiling.pick(random)
                    else -> palette.wall.pick(random)
                })
            }
        }
        // The boss room's doorway: accent columns either side and over it, with lights, so it reads as a gate.
        val door = bossWall.filter { (x, z) -> b.blocks[Pos(x, 1, z)] == Material.AIR }.toSet()
        if (door.isNotEmpty()) {
            val bossHeight = plans.first { it.boss }.height
            for ((x, z) in door) { b.set(x, 3, z, palette.accent); b.set(x, 4, z, palette.light); for (y in 5 until bossHeight) b.set(x, y, z, palette.accent) }
            for ((x, z) in bossWall) {
                if ((x to z) in door || door.none { (dx, dz) -> Math.abs(dx - x) <= 1 && Math.abs(dz - z) <= 1 }) continue
                for (y in 0 until bossHeight) b.set(x, y, z, if (y == 2) palette.light else palette.accent)
            }
        }
        val start = plans.first()
        val ordered = rooms.sortedBy { it.distance }.let { list -> list.filter { it.area != bossArea } + list.filter { it.area == bossArea } }
        return InstanceLayout(b.blocks, Pos(start.cx, 0, start.cz), rooms.drop(1).flatMap { it.spawns }, chests, bossSpot, ordered, details = b.details)
    }

    /**
     * A [width] x [length] cell maze (recursive backtracker: one path between any two cells), paths [cellSize]
     * wide and walls [wallHeight] high under a barrier roof. The start is cell 0,0; the exit is the cell farthest
     * from it. Dead ends get a chest with [chestChance] (0-100). [decor]: floor blocks along the walls and
     * vines/lichen growing down them (never in a cell's middle, so every path stays open).
     */
    fun maze(width: Int, length: Int, cellSize: Int, wallHeight: Int, roof: Boolean, chestChance: Int, palette: InstancePalette, random: Random,
             decor: DungeonDecor = DungeonDecor()): InstanceLayout {
        // east/south: a passage from this cell to the next one along x / z.
        val east = Array(width) { BooleanArray(length) }
        val south = Array(width) { BooleanArray(length) }
        val visited = Array(width) { BooleanArray(length) }
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.push(0 to 0); visited[0][0] = true
        while (stack.isNotEmpty()) {
            val (x, z) = stack.peek()
            val options = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
                .map { (dx, dz) -> x + dx to z + dz }
                .filter { (nx, nz) -> nx in 0 until width && nz in 0 until length && !visited[nx][nz] }
            if (options.isEmpty()) { stack.pop(); continue }
            val (nx, nz) = options[random.nextInt(options.size)]
            when {
                nx > x -> east[x][z] = true
                nx < x -> east[nx][z] = true
                nz > z -> south[x][z] = true
                else -> south[x][nz] = true
            }
            visited[nx][nz] = true
            stack.push(nx to nz)
        }
        fun neighbours(x: Int, z: Int): List<Pair<Int, Int>> = buildList {
            if (x + 1 < width && east[x][z]) add(x + 1 to z)
            if (x > 0 && east[x - 1][z]) add(x - 1 to z)
            if (z + 1 < length && south[x][z]) add(x to z + 1)
            if (z > 0 && south[x][z - 1]) add(x to z - 1)
        }
        // Distance from the start, for the exit.
        val distance = Array(width) { IntArray(length) { -1 } }
        val queue = ArrayDeque<Pair<Int, Int>>()
        queue.add(0 to 0); distance[0][0] = 0
        while (queue.isNotEmpty()) {
            val (x, z) = queue.poll()
            for ((nx, nz) in neighbours(x, z)) if (distance[nx][nz] < 0) { distance[nx][nz] = distance[x][z] + 1; queue.add(nx to nz) }
        }
        var exitCell = 0 to 0
        for (x in 0 until width) for (z in 0 until length) if (distance[x][z] > distance[exitCell.first][exitCell.second]) exitCell = x to z

        val step = cellSize + 1
        val sizeX = width * step + 1
        val sizeZ = length * step + 1
        val b = Builder(random)
        // Floor everywhere, walls everywhere, then carve cells and passages.
        for (x in 0 until sizeX) for (z in 0 until sizeZ) {
            b.set(x, -1, z, palette.floor)
            for (y in 0 until wallHeight) b.set(x, y, z, palette.wall)
            if (roof) b.set(x, wallHeight, z, Material.BARRIER)
        }
        fun cellOrigin(cx: Int, cz: Int) = (cx * step + 1) to (cz * step + 1)
        val paths = ArrayList<Pos>()
        for (cx in 0 until width) for (cz in 0 until length) {
            val (ox, oz) = cellOrigin(cx, cz)
            b.clear(Box(ox, 0, oz, ox + cellSize - 1, wallHeight - 1, oz + cellSize - 1))
            paths += Pos(ox + cellSize / 2, 0, oz + cellSize / 2)
            if (east[cx][cz]) b.clear(Box(ox + cellSize, 0, oz, ox + cellSize, wallHeight - 1, oz + cellSize - 1))
            if (south[cx][cz]) b.clear(Box(ox, 0, oz + cellSize, ox + cellSize - 1, wallHeight - 1, oz + cellSize))
            // Some light: a light block in the floor of every few cells.
            if ((cx + cz) % 3 == 0) b.set(ox + cellSize / 2, -1, oz + cellSize / 2, palette.light)
        }
        val (ex, ez) = cellOrigin(exitCell.first, exitCell.second)
        for (x in ex until ex + cellSize) for (z in ez until ez + cellSize) b.set(x, -1, z, palette.accent)
        val exit = Box(ex, 0, ez, ex + cellSize - 1, wallHeight - 1, ez + cellSize - 1)
        val (sx, sz) = cellOrigin(0, 0)
        val start = Pos(sx + cellSize / 2, 0, sz + cellSize / 2)
        val chests = ArrayList<Pos>()
        for (cx in 0 until width) for (cz in 0 until length) {
            if ((cx to cz) == (0 to 0) || (cx to cz) == exitCell) continue
            if (neighbours(cx, cz).size == 1 && random.nextInt(100) < chestChance) {
                val (ox, oz) = cellOrigin(cx, cz)
                chests += Pos(ox + cellSize / 2, 0, oz + cellSize / 2)
            }
        }
        // Decorations: only on a cell's edge spots against a wall, never its centre. The middle of an open side
        // isn't against a wall, so centre and passages stay free. None on the floor of the start and exit cells.
        if (cellSize >= 3) for (cx in 0 until width) for (cz in 0 until length) {
            val (ox, oz) = cellOrigin(cx, cz)
            val clearFloor = (cx to cz) == (0 to 0) || (cx to cz) == exitCell
            val walls = buildList {
                if (cz == 0 || !south[cx][cz - 1]) add("north")
                if (cz == length - 1 || !south[cx][cz]) add("south")
                if (cx == 0 || !east[cx - 1][cz]) add("west")
                if (cx == width - 1 || !east[cx][cz]) add("east")
            }
            for (i in 0 until cellSize) for (j in 0 until cellSize) {
                val sides = buildList {
                    if (j == 0 && "north" in walls) add("north")
                    if (j == cellSize - 1 && "south" in walls) add("south")
                    if (i == 0 && "west" in walls) add("west")
                    if (i == cellSize - 1 && "east" in walls) add("east")
                }
                if (sides.isEmpty() || (i == cellSize / 2 && j == cellSize / 2)) continue
                val x = ox + i
                val z = oz + j
                if (!clearFloor && random.nextInt(100) < decor.decorChance) decor.pickDecor(random)?.let { b.details[Pos(x, 0, z)] = it }
                if (random.nextInt(100) < decor.wallChance) {
                    val block = decor.pickWall(random) ?: continue
                    val side = sides[random.nextInt(sides.size)]
                    val down = 1 + random.nextInt(wallHeight)
                    for (y in wallHeight - 1 downTo wallHeight - down) {
                        if (y < 0 || Pos(x, y, z) in b.details) break
                        b.details[Pos(x, y, z)] = DungeonDecor.onFace(block, side)
                    }
                }
            }
        }
        val spawns = paths.filter { p -> (p.x - start.x) * (p.x - start.x) + (p.z - start.z) * (p.z - start.z) > (step * 3) * (step * 3) && p !in chests }
        return InstanceLayout(b.blocks, start, spawns, chests, Pos(ex + cellSize / 2, 0, ez + cellSize / 2), exit = exit, paths = paths, details = b.details)
    }
}
