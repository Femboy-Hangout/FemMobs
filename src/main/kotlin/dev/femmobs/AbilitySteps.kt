package dev.femmobs

import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Registry
import org.bukkit.Sound
import org.bukkit.entity.EntityType
import org.bukkit.entity.Projectile
import org.bukkit.potion.PotionEffectType

/** What one step of a `do:` ability does. */
enum class StepAction { DAMAGE, KNOCKBACK, EFFECT, FIRE, FREEZE, HEAL, LIGHTNING, PARTICLE, SOUND, PROJECTILE, SUMMON, TELEPORT }

/** Who a step works on: the ability's target, every player near the boss, or the boss itself. */
enum class StepTargets { TARGET, NEARBY, SELF }

/**
 * One step of a boss ability built in its file (`do:`). Each step names one action with its main value
 * (`damage: 6`, `effect: slowness`, `summon: frost_thrall`) plus the options that action uses.
 */
class AbilityStep(
    val action: StepAction,
    val targets: StepTargets,
    /** Around the boss, for `targets: nearby`. */
    val radius: Double = 5.0,
    /** Damage, heal, knockback power, or fire/freeze seconds. */
    val amount: Double = 0.0,
    val effect: PotionEffectType? = null,
    val level: Int = 1,
    val durationTicks: Int = 60,
    val particle: Particle? = null,
    val sound: Sound? = null,
    val volume: Float = 1f,
    val pitch: Float = 1f,
    /** Particles, projectiles or summoned mobs. */
    val count: Int = 1,
    /** Particle spread (blocks) or projectile spread (degrees between shots). */
    val spread: Double = 1.0,
    val projectile: Class<out Projectile>? = null,
    val speed: Double = 1.2,
    /** Summon: the mob profile. */
    val mob: String? = null,
    val maxAlive: Int = 4,
) {
    /** A step that does something to a player or the boss (not just a particle or sound). */
    val effectful: Boolean get() = action != StepAction.PARTICLE && action != StepAction.SOUND

    companion object {
        /**
         * Reads one `do:` row. [lookups] resolves names that need the server's registries (effects, sounds), so the
         * rest can be tested without a server.
         */
        fun parse(row: Map<*, *>, at: String, lookups: Lookups = Lookups.SERVER): AbilityStep {
            val actions = StepAction.entries.filter { row.containsKey(it.name.lowercase()) }
            require(actions.size == 1) {
                if (actions.isEmpty()) "$at needs one of: ${StepAction.entries.joinToString(", ") { it.name.lowercase() }}"
                else "$at has more than one action (${actions.joinToString(", ") { it.name.lowercase() }}); give each its own step"
            }
            val action = actions.single()
            val value = row[action.name.lowercase()]
            fun num(key: String, default: Double) = row[key]?.toString()?.toDoubleOrNull() ?: default
            fun int(key: String, default: Int) = row[key]?.toString()?.toIntOrNull() ?: default
            fun valueNum(): Double = value?.toString()?.toDoubleOrNull()
                ?: throw IllegalArgumentException("$at: ${action.name.lowercase()} needs a number")
            fun valueName(): String = value?.toString()?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("$at: ${action.name.lowercase()} needs a name")
            val defaultTargets = when (action) {
                StepAction.HEAL, StepAction.PARTICLE, StepAction.SOUND, StepAction.SUMMON, StepAction.PROJECTILE, StepAction.TELEPORT -> StepTargets.SELF
                else -> StepTargets.TARGET
            }
            val targets = row["targets"]?.toString()?.let { name ->
                runCatching { StepTargets.valueOf(name.uppercase()) }.getOrElse { throw IllegalArgumentException("$at: targets must be target, nearby or self") }
            } ?: defaultTargets
            val base = AbilityStep(action, targets, radius = num("radius", 5.0).coerceIn(1.0, 48.0))
            return when (action) {
                StepAction.DAMAGE, StepAction.HEAL -> base.copy(amount = valueNum().coerceIn(0.0, 1000.0))
                StepAction.KNOCKBACK -> base.copy(amount = valueNum().coerceIn(-4.0, 4.0))
                StepAction.FIRE, StepAction.FREEZE -> base.copy(amount = valueNum().coerceIn(0.0, 30.0))
                StepAction.EFFECT -> base.copy(effect = lookups.effect(valueName()) ?: throw IllegalArgumentException("$at: unknown effect '$value'"),
                    level = int("level", 1).coerceIn(1, 10), durationTicks = (num("duration", 3.0) * 20).toInt().coerceIn(1, 20 * 600))
                StepAction.LIGHTNING -> base
                StepAction.PARTICLE -> base.copy(particle = runCatching { Particle.valueOf(valueName().uppercase()) }.getOrElse { throw IllegalArgumentException("$at: unknown particle '$value'") },
                    count = int("count", 20).coerceIn(1, 500), spread = num("spread", 1.0).coerceIn(0.0, 24.0))
                StepAction.SOUND -> base.copy(sound = lookups.sound(valueName()) ?: throw IllegalArgumentException("$at: unknown sound '$value'"),
                    volume = num("volume", 1.0).toFloat().coerceIn(0f, 4f), pitch = num("pitch", 1.0).toFloat().coerceIn(0.5f, 2f))
                StepAction.PROJECTILE -> {
                    val type = runCatching { EntityType.valueOf(valueName().uppercase()) }.getOrNull()
                    val cls = type?.entityClass?.takeIf { Projectile::class.java.isAssignableFrom(it) }
                        ?: throw IllegalArgumentException("$at: '$value' isn't a projectile (small_fireball, fireball, arrow, snowball, wither_skull, ...)")
                    @Suppress("UNCHECKED_CAST")
                    base.copy(projectile = cls as Class<out Projectile>, count = int("count", 1).coerceIn(1, 10),
                        spread = num("spread", 8.0).coerceIn(0.0, 45.0), speed = num("speed", 1.2).coerceIn(0.1, 4.0))
                }
                StepAction.SUMMON -> base.copy(mob = valueName(), count = int("count", 1).coerceIn(1, 10), maxAlive = int("max-alive", 4).coerceIn(1, 30),
                    radius = num("radius", 4.0).coerceIn(1.0, 24.0))
                StepAction.TELEPORT -> {
                    require(valueName().equals("behind-target", true)) { "$at: teleport only knows behind-target" }
                    base
                }
            }
        }
    }

    fun copy(
        amount: Double = this.amount, effect: PotionEffectType? = this.effect, level: Int = this.level, durationTicks: Int = this.durationTicks,
        particle: Particle? = this.particle, sound: Sound? = this.sound, volume: Float = this.volume, pitch: Float = this.pitch,
        count: Int = this.count, spread: Double = this.spread, projectile: Class<out Projectile>? = this.projectile, speed: Double = this.speed,
        mob: String? = this.mob, maxAlive: Int = this.maxAlive, radius: Double = this.radius,
    ) = AbilityStep(action, targets, radius, amount, effect, level, durationTicks, particle, sound, volume, pitch, count, spread, projectile, speed, mob, maxAlive)

    /** Name lookups that need a running server. */
    interface Lookups {
        fun effect(name: String): PotionEffectType?
        fun sound(name: String): Sound?

        companion object {
            val SERVER = object : Lookups {
                override fun effect(name: String) = Registry.POTION_EFFECT_TYPE.get(key(name))
                override fun sound(name: String) = Registry.SOUNDS.get(key(name))
                private fun key(name: String) = NamespacedKey.fromString(name.lowercase().let { if (':' in it) it else "minecraft:$it" })
                    ?: throw IllegalArgumentException("'$name' isn't a valid name")
            }
        }
    }
}
