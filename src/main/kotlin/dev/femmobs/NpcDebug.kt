package dev.femmobs

import kotlin.math.sqrt

/** One saved NPC, as `/npc debug` sees it. */
internal data class NpcPoint(
    val id: String,
    val world: String,
    val x: Double, val y: Double, val z: Double,
    val placed: Boolean,
    val worldLoaded: Boolean,
    val built: Boolean,
)

/** What the player's client has of a built NPC, from their NPC view. */
internal enum class NpcShown { NO, YES, OLD_COPY }

/** Why a built NPC near the player is or isn't on their screen. */
internal enum class NpcNearState { SHOWN, OLD_COPY, NO_VIEW, TOO_FAR, CHUNK_NOT_SENT, WAITING, PENDING }

internal sealed interface NpcFinding {
    /** A built NPC in the player's world, close enough to list. */
    data class Near(val id: String, val distance: Double, val state: NpcNearState) : NpcFinding
    /** Saved in the player's world and close, but it has no packet entity (building it failed). */
    data class NotBuilt(val id: String, val distance: Double) : NpcFinding
    /** Saved at about this x/z, but in another world: the usual reason an NPC "vanished". */
    data class OtherWorld(val id: String, val world: String, val distance: Double) : NpcFinding
    /** Saved in a world that isn't loaded, so nobody can see it. */
    data class WorldMissing(val id: String, val world: String) : NpcFinding
    /** Nothing close: the nearest NPC in the player's world. */
    data class Nearest(val id: String, val distance: Double) : NpcFinding
    /** Nothing close and no NPC in the player's world at all. */
    data object NoneInWorld : NpcFinding
}

/**
 * Works out what `/npc debug` reports for a player at [x] [y] [z] in [world]. Pure, so it's tested without a server.
 * NPCs within [viewDistance] + 16 blocks are listed; [shown] and [chunkSent] come from the player's view (NPC id in).
 */
internal fun diagnoseNpcs(
    world: String, x: Double, y: Double, z: Double,
    viewDistance: Double,
    npcs: Collection<NpcPoint>,
    hasView: Boolean,
    waiting: Boolean,
    shown: (String) -> NpcShown,
    chunkSent: (String) -> Boolean,
): List<NpcFinding> {
    val listRadius = viewDistance + 16
    val findings = ArrayList<NpcFinding>()
    fun distance(n: NpcPoint) = sqrt((n.x - x) * (n.x - x) + (n.y - y) * (n.y - y) + (n.z - z) * (n.z - z))
    fun flatDistance(n: NpcPoint) = sqrt((n.x - x) * (n.x - x) + (n.z - z) * (n.z - z))

    val here = npcs.filter { it.placed && it.world == world }.map { it to distance(it) }
    val near = here.filter { it.second <= listRadius }.sortedBy { it.second }
    near.forEach { (n, d) ->
        if (!n.built) { findings += NpcFinding.NotBuilt(n.id, d); return@forEach }
        val state = when {
            shown(n.id) == NpcShown.YES -> NpcNearState.SHOWN
            shown(n.id) == NpcShown.OLD_COPY -> NpcNearState.OLD_COPY
            !hasView -> NpcNearState.NO_VIEW
            d > viewDistance -> NpcNearState.TOO_FAR
            !chunkSent(n.id) -> NpcNearState.CHUNK_NOT_SENT
            waiting -> NpcNearState.WAITING
            else -> NpcNearState.PENDING
        }
        findings += NpcFinding.Near(n.id, d, state)
    }
    npcs.filter { it.placed && it.world != world && flatDistance(it) <= listRadius }
        .sortedBy(::flatDistance)
        .forEach { findings += NpcFinding.OtherWorld(it.id, it.world, flatDistance(it)) }
    npcs.filter { it.placed && !it.worldLoaded }.sortedBy { it.id }
        .forEach { findings += NpcFinding.WorldMissing(it.id, it.world) }
    if (near.isEmpty()) {
        val nearest = here.minByOrNull { it.second }
        findings += if (nearest != null) NpcFinding.Nearest(nearest.first.id, nearest.second) else NpcFinding.NoneInWorld
    }
    return findings
}
