package dev.femmobs

import kotlin.test.Test
import kotlin.test.assertEquals

/** Instance difficulties multiply the amounts in give and xp reward commands (2.5.0). */
class RewardScaleTest {
    @Test
    fun `give and xp amounts are multiplied`() {
        assertEquals("minecraft:give Ann minecraft:diamond 6", RewardCommands.scaled("minecraft:give Ann minecraft:diamond 3", 2.0))
        assertEquals("minecraft:xp add Ann 9 levels", RewardCommands.scaled("minecraft:xp add Ann 6 levels", 1.5))
        assertEquals("give Ann minecraft:emerald 2", RewardCommands.scaled("give Ann minecraft:emerald", 1.5))
    }

    @Test
    fun `at least one, and other commands are left alone`() {
        assertEquals("minecraft:give Ann minecraft:diamond 1", RewardCommands.scaled("minecraft:give Ann minecraft:diamond 1", 0.3))
        assertEquals("effect give Ann speed 10", RewardCommands.scaled("effect give Ann speed 10", 3.0))
        assertEquals("minecraft:give Ann minecraft:diamond 3", RewardCommands.scaled("minecraft:give Ann minecraft:diamond 3", 1.0))
    }
}
