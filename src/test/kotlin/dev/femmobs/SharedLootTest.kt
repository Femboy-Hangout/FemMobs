package dev.femmobs

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** Shared boss items (platinum) split by damage share (2.4.0). */
class SharedLootTest {
    private val a = UUID.randomUUID()
    private val b = UUID.randomUUID()
    private val c = UUID.randomUUID()

    @Test
    fun `the pot grows a quarter per helper`() {
        assertEquals(6, sharedPot(6, helpers = 0, bonus = 0.25))
        assertEquals(9, sharedPot(6, helpers = 2, bonus = 0.25))
        assertEquals(4, sharedPot(4, helpers = 0, bonus = 0.25))
        assertEquals(5, sharedPot(4, helpers = 1, bonus = 0.25))
    }

    @Test
    fun `cuts follow damage, everyone gets at least one, the winner gets the rest`() {
        assertEquals(mapOf(a to 6, b to 2, c to 1), splitShared(9, linkedMapOf(a to 60.0, b to 30.0, c to 10.0), winner = a))
        // Alone: everything.
        assertEquals(mapOf(a to 6), splitShared(6, mapOf(a to 500.0), winner = a))
        // Even split of an odd pot: the leftover nugget goes to the winner.
        assertEquals(mapOf(a to 3, b to 2), splitShared(5, linkedMapOf(a to 50.0, b to 50.0), winner = a))
        // The winner (closest to the boss, others left) can have less damage than a helper and still gets the rest.
        assertEquals(mapOf(a to 2, b to 3), splitShared(5, linkedMapOf(a to 40.0, b to 60.0), winner = a))
    }

    @Test
    fun `the total handed out matches the pot unless the minimums need more`() {
        val split = splitShared(10, linkedMapOf(a to 70.0, b to 20.0, c to 10.0), winner = a)
        assertEquals(10, split.values.sum())
        // Three players, a pot of 2: everyone still gets one.
        assertEquals(mapOf(a to 1, b to 1, c to 1), splitShared(2, linkedMapOf(a to 80.0, b to 15.0, c to 5.0), winner = a))
    }
}
