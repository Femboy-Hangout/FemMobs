package dev.femmobs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NpcZonesTest {
    private fun npc(id: String, quest: String? = "timber", protect: Int? = null, world: String = "world", x: Double = 0.0, y: Double = 64.0, z: Double = 0.0) =
        NpcSpec(id = id, name = id, world = world, x = x, y = y, z = z, yaw = 0f, pitch = 0f, quest = quest, protect = protect)

    @Test
    fun `quest NPCs get the default, others only their own`() {
        assertEquals(5, NpcZones.radiusOf(npc("jack"), 5))
        assertEquals(0, NpcZones.radiusOf(npc("driver", quest = null), 5))
        assertEquals(3, NpcZones.radiusOf(npc("driver", quest = null, protect = 3), 5))
        assertEquals(0, NpcZones.radiusOf(npc("jack", protect = 0), 5))
    }

    @Test
    fun `the zone reaches the radius in every direction and no further`() {
        val zones = NpcZones.of(listOf(npc("jack", x = -26.5, z = -6.5)), 5)   // stands in block -27 64 -7
        for ((x, y, z) in listOf(Triple(-27, 64, -7), Triple(-32, 59, -12), Triple(-22, 69, -2))) assertNotNull(zones.at("world", x, y, z))
        for ((x, y, z) in listOf(Triple(-33, 64, -7), Triple(-21, 64, -7), Triple(-27, 58, -7), Triple(-27, 70, -7), Triple(-27, 64, -1))) assertNull(zones.at("world", x, y, z))
        assertNull(zones.at("spawn", -27, 64, -7))
    }

    @Test
    fun `NPCs without a place have no zone`() {
        assertNull(NpcZones.of(listOf(npc("adam", world = "")), 5).at("", 0, 64, 0))
    }
}
