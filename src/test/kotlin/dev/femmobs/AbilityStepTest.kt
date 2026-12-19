package dev.femmobs

import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.potion.PotionEffectType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** `do:` steps of a boss ability, read the way a mob file writes them (names that need a server aren't looked up). */
class AbilityStepTest {
    private val noServer = object : AbilityStep.Lookups {
        override fun effect(name: String): PotionEffectType? = null
        override fun sound(name: String): Sound? = null
    }
    private fun parse(vararg row: Pair<String, Any>) = AbilityStep.parse(mapOf(*row), "test", noServer)

    @Test
    fun `steps read their value and defaults`() {
        val damage = parse("damage" to 6, "targets" to "nearby", "radius" to 7)
        assertEquals(StepAction.DAMAGE, damage.action)
        assertEquals(StepTargets.NEARBY, damage.targets)
        assertEquals(6.0, damage.amount)
        assertEquals(7.0, damage.radius)
        assertEquals(StepTargets.TARGET, parse("knockback" to -1.5).targets)
        assertEquals(-1.5, parse("knockback" to -1.5).amount)
        assertEquals(StepTargets.SELF, parse("heal" to 10).targets)
        val particle = parse("particle" to "flame", "count" to 40)
        assertEquals(Particle.FLAME, particle.particle)
        assertEquals(40, particle.count)
        val summon = parse("summon" to "frost_thrall", "count" to 2)
        assertEquals("frost_thrall", summon.mob)
        assertEquals(2, summon.count)
        assertNull(parse("lightning" to true).mob)
    }

    @Test
    fun `mistakes are reported with where they are`() {
        assertFailsWith<IllegalArgumentException> { parse("radius" to 3) }
        assertFailsWith<IllegalArgumentException> { parse("damage" to 3, "heal" to 2) }
        assertFailsWith<IllegalArgumentException> { parse("damage" to "lots") }
        assertFailsWith<IllegalArgumentException> { parse("particle" to "nope") }
        assertFailsWith<IllegalArgumentException> { parse("effect" to "slowness") } // unknown without a server
        assertFailsWith<IllegalArgumentException> { parse("damage" to 3, "targets" to "everyone") }
        assertFailsWith<IllegalArgumentException> { parse("teleport" to "somewhere") }
    }
}
