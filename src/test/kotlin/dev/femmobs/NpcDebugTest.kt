package dev.femmobs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What `/npc debug` says about the NPCs around a player (diagnoseNpcs in NpcDebug.kt). */
class NpcDebugTest {
    private fun npc(id: String, world: String = "spawn", x: Double = 0.0, z: Double = 0.0, placed: Boolean = true,
                    loaded: Boolean = true, built: Boolean = true) = NpcPoint(id, world, x, 64.0, z, placed, loaded, built)

    private fun diagnose(npcs: List<NpcPoint>, hasView: Boolean = true, waiting: Boolean = false,
                         shown: Set<String> = emptySet(), oldCopies: Set<String> = emptySet(), chunks: Set<String>? = null) =
        diagnoseNpcs("spawn", 0.0, 64.0, 0.0, 48.0, npcs, hasView, waiting,
            shown = { id -> when (id) { in shown -> NpcShown.YES; in oldCopies -> NpcShown.OLD_COPY; else -> NpcShown.NO } },
            chunkSent = { id -> chunks?.contains(id) ?: true })

    @Test
    fun `an NPC saved in another world at the same spot is pointed out`() {
        // The bus driver case: same coordinates, but saved in "world" instead of "spawn".
        val found = diagnose(listOf(npc("bus_driver", world = "world", x = 3.0, z = 4.0)))
        assertEquals(listOf(NpcFinding.OtherWorld("bus_driver", "world", 5.0), NpcFinding.NoneInWorld), found)
    }

    @Test
    fun `each close NPC says why it is or isn't shown`() {
        val npcs = listOf(
            npc("shown", x = 1.0), npc("old", x = 2.0), npc("far", x = 60.0), npc("chunk", x = 3.0), npc("soon", x = 4.0),
        )
        val found = diagnose(npcs, shown = setOf("shown"), oldCopies = setOf("old"), chunks = setOf("shown", "old", "far", "soon"))
        assertEquals(
            listOf("shown" to NpcNearState.SHOWN, "old" to NpcNearState.OLD_COPY, "chunk" to NpcNearState.CHUNK_NOT_SENT,
                "soon" to NpcNearState.PENDING, "far" to NpcNearState.TOO_FAR),
            found.filterIsInstance<NpcFinding.Near>().map { it.id to it.state })
    }

    @Test
    fun `waiting and a missing view come before the other reasons`() {
        assertEquals(NpcNearState.WAITING, (diagnose(listOf(npc("a")), waiting = true).single() as NpcFinding.Near).state)
        assertEquals(NpcNearState.NO_VIEW, (diagnose(listOf(npc("a", x = 60.0)), hasView = false).single() as NpcFinding.Near).state)
    }

    @Test
    fun `saved but not built, and worlds that aren't loaded`() {
        val found = diagnose(listOf(npc("broken", x = 2.0, built = false), npc("lost", world = "old_world", x = 900.0, loaded = false, built = false)))
        assertEquals(listOf(NpcFinding.NotBuilt("broken", 2.0), NpcFinding.WorldMissing("lost", "old_world")), found)
    }

    @Test
    fun `with nothing close, the nearest NPC in the world is named`() {
        val found = diagnose(listOf(npc("far_away", x = 300.0), npc("farther", x = -500.0), npc("unplaced", placed = false, world = "")))
        assertEquals(listOf(NpcFinding.Nearest("far_away", 300.0)), found)
        assertTrue(diagnose(emptyList()).single() == NpcFinding.NoneInWorld)
    }
}
