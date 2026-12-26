package dev.femmobs

import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.data.Directional
import org.bukkit.entity.Enemy
import org.bukkit.entity.Player
import org.bukkit.event.Cancellable
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockBurnEvent
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockFertilizeEvent
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockIgniteEvent
import org.bukkit.event.block.BlockMultiPlaceEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.event.hanging.HangingPlaceEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.world.StructureGrowEvent
import kotlin.math.abs
import kotlin.math.floor

/** The protected cube around one NPC: [radius] blocks in every direction from the block it stands in. */
class NpcZone(val npc: String, val name: String, val x: Int, val y: Int, val z: Int, val radius: Int) {
    fun contains(bx: Int, by: Int, bz: Int) = abs(bx - x) <= radius && abs(by - y) <= radius && abs(bz - z) <= radius
}

/** Every NPC's zone by world name. Immutable; NpcFeature makes a new one whenever an NPC changes. */
class NpcZones private constructor(private val byWorld: Map<String, List<NpcZone>>) {
    fun at(world: String, x: Int, y: Int, z: Int): NpcZone? = byWorld[world]?.firstOrNull { it.contains(x, y, z) }

    companion object {
        const val MAX_RADIUS = 32
        val NONE = NpcZones(emptyMap())

        /** The NPC's own `protect`, else [default] for quest NPCs and nothing for the rest. */
        fun radiusOf(npc: NpcSpec, default: Int): Int = npc.protect ?: if (npc.quest != null) default else 0

        fun of(npcs: Collection<NpcSpec>, default: Int): NpcZones = NpcZones(
            npcs.filter { it.placed && radiusOf(it, default) > 0 }
                .groupBy({ it.world }) { NpcZone(it.id, it.name, floor(it.x).toInt(), floor(it.y).toInt(), floor(it.z).toInt(), radiusOf(it, default)) })
    }
}

/**
 * Keeps the blocks around NPCs as they are (`npcs.protect-radius`, `/npc set <id> protect`). Using things (doors,
 * chests, buttons) is fine. Admins in creative can build. Only cancels, so other protection plugins still count.
 */
class NpcProtection(private val plugin: FemMobsPlugin, private val zones: () -> NpcZones) : Listener {
    private fun zone(block: Block): NpcZone? = zones().at(block.world.name, block.x, block.y, block.z)
    private fun inZone(block: Block) = zone(block) != null

    private fun mayBuild(player: Player) = player.gameMode == GameMode.CREATIVE && player.hasPermission("femmobs.admin")

    private fun guard(event: Cancellable, player: Player?, block: Block) {
        val zone = zone(block) ?: return
        if (player != null && mayBuild(player)) return
        event.isCancelled = true
        if (player != null && !Texts.isOff("npc-protected")) player.sendActionBar(Texts.parse("npc-protected", "npc" to MiniText.parse(zone.name)))
    }

    // ---------------------------------------------------------------- players

    @EventHandler(ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) = guard(event, event.player, event.block)

    @EventHandler(ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        // Beds and doors: the other half can be the one inside.
        val block = (event as? BlockMultiPlaceEvent)?.replacedBlockStates?.map { it.block }?.firstOrNull(::inZone) ?: event.block
        guard(event, event.player, block)
    }

    @EventHandler(ignoreCancelled = true)
    fun onBucket(event: PlayerBucketEmptyEvent) = guard(event, event.player, event.block)

    @EventHandler(ignoreCancelled = true)
    fun onBucketFill(event: PlayerBucketFillEvent) = guard(event, event.player, event.block)

    /** Trampling crops. */
    @EventHandler(priority = EventPriority.LOW)
    fun onStep(event: PlayerInteractEvent) {
        val block = event.clickedBlock ?: return
        if (event.action == Action.PHYSICAL && block.type == Material.FARMLAND && inZone(block) && !mayBuild(event.player)) event.isCancelled = true
    }

    @EventHandler(ignoreCancelled = true)
    fun onHang(event: HangingPlaceEvent) = guard(event, event.player, event.entity.location.block)

    @EventHandler(ignoreCancelled = true)
    fun onUnhang(event: HangingBreakEvent) {
        // Its wall is gone (an admin took it away): let it fall.
        if (event.cause == HangingBreakEvent.RemoveCause.PHYSICS) return
        guard(event, (event as? HangingBreakByEntityEvent)?.remover as? Player, event.entity.location.block)
    }

    // ---------------------------------------------------------------- everything else

    /** Endermen, falling sand, ravagers, and players stripping logs or tilling. */
    @EventHandler(ignoreCancelled = true)
    fun onChange(event: EntityChangeBlockEvent) = guard(event, event.entity as? Player, event.block)

    @EventHandler(ignoreCancelled = true)
    fun onExplode(event: EntityExplodeEvent) { event.blockList().removeIf(::inZone) }

    @EventHandler(ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) { event.blockList().removeIf(::inZone) }

    @EventHandler(ignoreCancelled = true)
    fun onIgnite(event: BlockIgniteEvent) = guard(event, event.player, event.block)

    @EventHandler(ignoreCancelled = true)
    fun onBurn(event: BlockBurnEvent) { if (inZone(event.block)) event.isCancelled = true }

    /** Water and lava stay out; what's already inside keeps flowing. */
    @EventHandler(ignoreCancelled = true)
    fun onFlow(event: BlockFromToEvent) { if (inZone(event.toBlock) && !inZone(event.block)) event.isCancelled = true }

    @EventHandler(ignoreCancelled = true)
    fun onPush(event: BlockPistonExtendEvent) {
        if (inZone(event.block.getRelative(event.direction)) || event.blocks.any { inZone(it) || inZone(it.getRelative(event.direction)) }) event.isCancelled = true
    }

    @EventHandler(ignoreCancelled = true)
    fun onPull(event: BlockPistonRetractEvent) {
        // Which way `direction` points on a retract has changed between versions, so both sides count.
        if (event.blocks.any { inZone(it) || inZone(it.getRelative(event.direction)) || inZone(it.getRelative(event.direction.oppositeFace)) }) event.isCancelled = true
    }

    /** Dispensers emptying buckets or lighting fires into the zone. */
    @EventHandler(ignoreCancelled = true)
    fun onDispense(event: BlockDispenseEvent) {
        val type = event.item.type
        if (!type.name.endsWith("BUCKET") && type != Material.FLINT_AND_STEEL && type != Material.FIRE_CHARGE && !type.name.endsWith("SHULKER_BOX")) return
        val facing = (event.block.blockData as? Directional)?.facing ?: return
        if (inZone(event.block.getRelative(facing))) event.isCancelled = true
    }

    /** Trees and bone meal from outside grow around the zone. */
    @EventHandler(ignoreCancelled = true)
    fun onGrow(event: StructureGrowEvent) { event.blocks.removeIf { inZone(it.block) } }

    @EventHandler(ignoreCancelled = true)
    fun onFertilize(event: BlockFertilizeEvent) { event.blocks.removeIf { inZone(it.block) } }

    @EventHandler(ignoreCancelled = true)
    fun onSpawn(event: CreatureSpawnEvent) {
        if (event.spawnReason !in NATURAL || event.entity !is Enemy || !plugin.config.getBoolean("npcs.protect-from-mobs", true)) return
        if (inZone(event.location.block)) event.isCancelled = true
    }

    private companion object {
        val NATURAL = setOf(SpawnReason.NATURAL, SpawnReason.JOCKEY, SpawnReason.REINFORCEMENTS, SpawnReason.PATROL)
    }
}
