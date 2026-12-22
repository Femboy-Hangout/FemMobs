package dev.femmobs

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Registry
import org.bukkit.Sound
import org.bukkit.attribute.Attribute
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mob
import org.bukkit.entity.Player
import org.bukkit.entity.SmallFireball
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.util.Vector
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.logging.Level
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** The ready-made abilities, plus CUSTOM: one built from `do:` steps ([AbilityStep]). */
enum class AbilityType { SLAM, FIREBALL, AURA, SUMMON, TELEPORT, LIGHTNING, EMPOWER, CUSTOM }

/** One boss ability. Unused options are ignored by the types that don't need them. */
class AbilitySpec(
    val type: AbilityType,
    val cooldownTicks: Int,
    /** Only used while the boss's health is at or below this fraction (1.0 = always). */
    val belowHealth: Double,
    /** How far away a target player may be. */
    val range: Double,
    /** Area size for slam / aura, spread for summon. */
    val radius: Double,
    val damage: Double,
    val power: Double,
    val fireSeconds: Int,
    val effect: PotionEffectType?,
    val level: Int,
    val durationTicks: Int,
    val summon: String?,
    val count: Int,
    val maxSummons: Int,
    val minRange: Double,
    /** Optional action-bar text shown to nearby players when the ability fires. */
    val message: String?,
    /** Overrides the ability's particle (slam, aura). */
    val particle: Particle?,
    /** Powder-snow freezing applied to hit players (slam, aura, lightning). */
    val freezeSeconds: Int,
    /**
     * Summon only: health fractions (highest first) at which this summon fires once each, as the boss drops
     * past them, instead of on a cooldown. Empty = a normal cooldown ability.
     */
    val atHealth: List<Double> = emptyList(),
    /** A `do:` ability's own name (for menus and simulation reports). */
    val name: String? = null,
    /** A `do:` ability's steps, run in order. */
    val steps: List<AbilityStep> = emptyList(),
) {
    /** How menus and reports call it: its name, else its type. */
    val label: String get() = name ?: type.name.lowercase()

    /** Every mob profile it can summon. */
    val summonMobs: List<String> get() = listOfNotNull(summon) + steps.mapNotNull { it.mob }
}

class BossSpec(
    val healthBarColor: BossBar.Color?,
    val healthBarRange: Double,
    val deathMessage: String?,
    val particle: Particle?,
    val particleCount: Int,
    val abilities: List<AbilitySpec>,
    /** Least time between two `at-health` summon waves, so a fast kill can't bring them all at once. */
    val waveGapTicks: Int = 200,
)

fun loadBossSpec(path: String, section: ConfigurationSection): BossSpec {
    val particle = section.getString("particle")?.let { name ->
        particleOf(name) ?: run { throw IllegalArgumentException("Unknown particle '$name' in $path.particle") }
    }
    val barColor = section.getString("health-bar")?.takeUnless { it.equals("none", true) }?.let { name ->
        runCatching { BossBar.Color.valueOf(name.uppercase()) }.getOrElse { throw IllegalArgumentException("Unknown health-bar color '$name' in $path") }
    }
    val abilities = section.getMapList("abilities").mapIndexed { index, row ->
        val at = "$path.abilities[$index]"
        fun num(key: String, default: Double) = row[key]?.toString()?.toDoubleOrNull() ?: default
        fun int(key: String, default: Int) = row[key]?.toString()?.toIntOrNull() ?: default
        val steps = (row["do"] as? List<*>)?.mapIndexed { stepIndex, step ->
            AbilityStep.parse(step as? Map<*, *> ?: throw IllegalArgumentException("$at.do[$stepIndex] must be a step like 'damage: 6'"), "$at.do[$stepIndex]")
        }
        require(row["do"] == null || steps != null) { "$at.do must be a list of steps" }
        require(steps == null || row["type"] == null) { "$at has both a type and do: steps; use one" }
        if (steps != null) require(steps.isNotEmpty()) { "$at.do has no steps" }
        val type = if (steps != null) AbilityType.CUSTOM else row["type"]?.toString()?.let { name ->
            runCatching { AbilityType.valueOf(name.uppercase()) }.getOrNull()?.takeIf { it != AbilityType.CUSTOM } ?: throw IllegalArgumentException(
                "Unknown ability type '$name' at $at (slam, fireball, aura, summon, teleport, lightning, empower, or your own steps under do:)")
        } ?: throw IllegalArgumentException("Missing ability type (or do: steps) at $at")
        val effect = row["effect"]?.toString()?.let { name ->
            Registry.POTION_EFFECT_TYPE.get(namespaced(if (':' in name) name else "minecraft:$name"))
                ?: throw IllegalArgumentException("Unknown effect '$name' at $at")
        }
        if (type == AbilityType.SUMMON) require(row["summon"] != null) { "summon ability needs a 'summon' mob profile at $at" }
        val atHealth = when (val raw = row["at-health"]) {
            null -> emptyList()
            is List<*> -> raw.map { it.toString().toDoubleOrNull() ?: throw IllegalArgumentException("at-health needs numbers (percent) at $at") }
            else -> listOf(raw.toString().toDoubleOrNull() ?: throw IllegalArgumentException("at-health needs numbers (percent) at $at"))
        }.map { (it / 100.0).coerceIn(0.0, 1.0) }.distinct().sortedDescending()
        require(atHealth.isEmpty() || type == AbilityType.SUMMON) { "at-health only works on summon abilities at $at" }
        if (type == AbilityType.AURA) require(effect != null || int("fire-seconds", 0) > 0 || int("freeze-seconds", 0) > 0) { "aura ability needs an effect, fire-seconds or freeze-seconds at $at" }
        if (type == AbilityType.EMPOWER) require(effect != null) { "empower ability needs an effect (given to the boss itself) at $at" }
        val abilityParticle = row["particle"]?.toString()?.let { name ->
            particleOf(name) ?: run { throw IllegalArgumentException("Unknown particle '$name' at $at") }
        }
        AbilitySpec(
            type = type,
            cooldownTicks = (num("cooldown", 10.0) * 20).roundToInt().coerceAtLeast(10),
            belowHealth = (num("below-health", 100.0) / 100.0).coerceIn(0.0, 1.0),
            range = num("range", 16.0).coerceIn(1.0, 48.0),
            radius = num("radius", 5.0).coerceIn(1.0, 24.0),
            damage = num("damage", 0.0).coerceAtLeast(0.0),
            power = num("power", 1.0).coerceIn(0.0, 4.0),
            fireSeconds = int("fire-seconds", 0).coerceAtLeast(0),
            effect = effect,
            level = int("level", 1).coerceIn(1, 10),
            durationTicks = (num("duration", 3.0) * 20).roundToInt().coerceAtLeast(1),
            summon = row["summon"]?.toString(),
            count = int("count", 1).coerceIn(1, 10),
            maxSummons = int("max-alive", 4).coerceIn(1, 30),
            minRange = num("min-range", 0.0).coerceAtLeast(0.0),
            message = row["message"]?.toString(),
            particle = abilityParticle,
            freezeSeconds = int("freeze-seconds", 0).coerceIn(0, 30),
            atHealth = atHealth,
            name = row["name"]?.toString(),
            steps = steps ?: emptyList(),
        )
    }
    return BossSpec(
        healthBarColor = barColor,
        healthBarRange = section.getDouble("health-bar-range", 40.0).coerceIn(8.0, 128.0),
        deathMessage = section.getString("death-message"),
        particle = particle,
        particleCount = section.getInt("particle-count", 4).coerceIn(0, 40),
        abilities = abilities,
        waveGapTicks = (section.getDouble("wave-gap-seconds", 10.0) * 20).roundToInt().coerceIn(0, 20 * 300),
    )
}

/**
 * Runs boss behavior. Each boss gets a task on its own entity scheduler (so it follows the boss across
 * Folia regions) that shows particles, updates its health bar, and uses its abilities on nearby players.
 */
class BossFeature(private val plugin: FemMobsPlugin) {
    private inner class BossState(val entity: LivingEntity, val profile: MobProfile, val spec: BossSpec) {
        val cooldowns = IntArray(spec.abilities.size) { index -> spec.abilities[index].cooldownTicks / 2 }
        val summons: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        /** Per ability, which `at-health` waves have fired; tries counts failed attempts at the next one. */
        val wavesDone = Array(spec.abilities.size) { BooleanArray(spec.abilities[it].atHealth.size) }
        val waveTries = IntArray(spec.abilities.size)
        /** Ticks until the next wave may come (`wave-gap-seconds`). */
        var waveWait = 0
        val viewers: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        val bar: BossBar? = spec.healthBarColor?.let { BossBar.bossBar(Component.text(profile.name), 1f, it, BossBar.Overlay.NOTCHED_10) }
        @Volatile var task: ScheduledTask? = null
        /** Where it was at its last tick (world, x, y, z), for checks from other threads ([anyNear]). */
        @Volatile var spot: Pair<UUID, org.bukkit.util.Vector> = entity.world.uid to entity.location.toVector()
    }

    /** A living boss within [radius] blocks of [location] (positions as of each boss's last tick; any thread). */
    fun anyNear(location: org.bukkit.Location, radius: Double): Boolean {
        val world = location.world?.uid ?: return false
        val here = location.toVector()
        return bosses.values.any { state -> state.spot.first == world && state.spot.second.distanceSquared(here) <= radius * radius }
    }

    private val bosses = ConcurrentHashMap<UUID, BossState>()
    private val mini = MiniMessage.miniMessage()

    /** Applies the colored glow and starts boss behavior for a freshly spawned or reloaded profile mob. */
    fun attach(entity: LivingEntity, profile: MobProfile) {
        profile.glowColor?.let { color -> glowTeam(entity, color) }
        val spec = profile.boss ?: return
        if (bosses.containsKey(entity.uniqueId)) return
        val state = BossState(entity, profile, spec)
        // A boss re-attached after its chunk reloaded doesn't repeat the waves for health it already lost.
        val fraction = healthFraction(entity)
        spec.abilities.forEachIndexed { i, ability ->
            ability.atHealth.forEachIndexed { w, threshold -> if (fraction <= threshold) state.wavesDone[i][w] = true }
        }
        bosses[entity.uniqueId] = state
        state.task = entity.scheduler.runAtFixedRate(plugin, { tick(state) }, { cleanup(state, removeSummons = false) }, 1L, TICK_INTERVAL)
    }

    fun isBoss(entity: Entity) = bosses.containsKey(entity.uniqueId)

    /** The boss died: announce it, remove its summons, hide its bar. */
    fun onDeath(entity: LivingEntity, killer: Player?) {
        val state = bosses[entity.uniqueId] ?: return
        // Test fights from /femmobs simulate aren't announced to the server.
        if (!plugin.simulation.isSimulated(entity) && !plugin.instances.isInstanceMob(entity)) (state.spec.deathMessage ?: plugin.chat.bossDeath).let { message ->
            Bukkit.getServer().sendMessage(mini.deserialize(message, TagResolver.resolver(
                Placeholder.unparsed("mob", state.profile.name),
                Placeholder.unparsed("killer", killer?.name ?: "an unknown hero"),
            )))
        }
        cleanup(state, removeSummons = true)
    }

    /** Removed for another reason (despawn, plugin stop, /kill): no announcement, summons go too. */
    fun onGone(entity: Entity) {
        bosses[entity.uniqueId]?.let { cleanup(it, removeSummons = true) }
    }

    fun shutdown() = bosses.values.toList().forEach { cleanup(it, removeSummons = false) }

    private fun cleanup(state: BossState, removeSummons: Boolean) {
        if (bosses.remove(state.entity.uniqueId, state).not()) return
        state.task?.cancel()
        state.bar?.let { bar -> state.viewers.forEach { id -> Bukkit.getPlayer(id)?.hideBossBar(bar) } }
        state.viewers.clear()
        if (removeSummons) state.summons.forEach { id ->
            Bukkit.getEntity(id)?.let { summon -> summon.scheduler.run(plugin, { summon.remove() }, null) }
        }
    }

    // ---------------------------------------------------------------- ticking

    private fun tick(state: BossState) {
        val boss = state.entity
        if (!boss.isValid || boss.isDead) return
        state.spot = boss.world.uid to boss.location.toVector()
        val max = boss.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
        val fraction = healthFraction(boss)
        state.spec.particle?.let { particle ->
            if (state.spec.particleCount > 0) {
                boss.world.spawnParticle(particle, boss.location.add(0.0, boss.height / 2, 0.0), state.spec.particleCount,
                    boss.width / 2, boss.height / 3, boss.width / 2, 0.01, particleData(particle))
            }
        }
        state.bar?.let { bar -> updateBar(state, bar, fraction, max) }
        state.summons.removeIf { id -> Bukkit.getEntity(id)?.isValid != true }

        summonWaves(state, fraction)

        // Count down every cooldown, then use at most one ready ability this tick.
        for (i in state.cooldowns.indices) if (state.cooldowns[i] > 0) state.cooldowns[i] -= TICK_INTERVAL.toInt()
        for ((i, ability) in state.spec.abilities.withIndex()) {
            if (ability.atHealth.isNotEmpty() || state.cooldowns[i] > 0 || fraction > ability.belowHealth) continue
            val target = target(boss, ability.range) ?: continue
            inAbility.set(true)
            val used = try {
                runCatching { use(state, ability, target) }.getOrElse { error ->
                    plugin.logger.log(Level.WARNING, "Boss ability ${ability.type} of '${state.profile.key}' failed", error)
                    true
                }
            } finally { inAbility.set(false) }
            if (used) {
                plugin.simulation.onAbility(boss, ability.label)
                state.cooldowns[i] = ability.cooldownTicks
                ability.message?.let { text -> nearbyPlayers(boss, Tuning.current.bossMessageRange).forEach { it.sendActionBar(mini.deserialize(text, Placeholder.unparsed("mob", state.profile.name))) } }
                break
            }
        }
    }

    /**
     * `at-health` summons: one wave each time the boss first drops to a threshold, whatever its cooldowns, other
     * abilities or summon limit, and even when no player is in range. Waves are at least `wave-gap-seconds` apart
     * (default 10), so a big hit past two thresholds, or a fast kill, doesn't bring them all at once. A wave that can't place a single mob (no room, blocked
     * by a protection plugin) is retried for a few ticks, then skipped.
     */
    private fun summonWaves(state: BossState, fraction: Double) {
        if (state.waveWait > 0) { state.waveWait -= TICK_INTERVAL.toInt(); return }
        for ((i, ability) in state.spec.abilities.withIndex()) {
            val done = state.wavesDone[i]
            val wave = ability.atHealth.indices.firstOrNull { !done[it] && fraction <= ability.atHealth[it] } ?: continue
            val spawned = runCatching { summon(state, ability, target(state.entity, ability.range), ignoreLimit = true) }.getOrElse { error ->
                plugin.logger.log(Level.WARNING, "Summon wave of '${state.profile.key}' failed", error)
                0
            }
            if (spawned > 0 || ++state.waveTries[i] >= WAVE_TRIES) {
                done[wave] = true
                state.waveTries[i] = 0
            }
            if (spawned > 0) {
                state.waveWait = state.spec.waveGapTicks
                plugin.simulation.onAbility(state.entity, ability.label)
                ability.message?.let { text -> nearbyPlayers(state.entity, Tuning.current.bossMessageRange).forEach { it.sendActionBar(mini.deserialize(text, Placeholder.unparsed("mob", state.profile.name))) } }
            } else if (done[wave]) {
                plugin.logger.warning("${state.profile.key} couldn't summon its ${(ability.atHealth[wave] * 100).roundToInt()}% wave of ${ability.summon} (no room or another plugin blocked it).")
            }
            return
        }
    }

    private fun healthFraction(entity: LivingEntity): Double {
        val max = entity.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
        return (entity.health / max).coerceIn(0.0, 1.0)
    }

    private fun updateBar(state: BossState, bar: BossBar, fraction: Double, max: Double) {
        // A boss scaled for more players takes less damage; show the health that amounts to.
        val scale = plugin.eventHealthMultiplier(state.entity)
        bar.name(Component.text(state.profile.name, state.profile.nameColor)
            .append(Texts.parse("boss-bar-health", "health" to (state.entity.health * scale).roundToInt(), "max" to (max * scale).roundToInt())))
        bar.progress(fraction.toFloat())
        val near = nearbyPlayers(state.entity, state.spec.healthBarRange, includeSpectators = true).map { it.uniqueId }.toSet()
        near.forEach { id -> if (state.viewers.add(id)) Bukkit.getPlayer(id)?.showBossBar(bar) }
        state.viewers.filter { it !in near }.forEach { id ->
            state.viewers.remove(id)
            Bukkit.getPlayer(id)?.hideBossBar(bar)
        }
    }

    // ---------------------------------------------------------------- abilities

    private fun use(state: BossState, ability: AbilitySpec, target: LivingEntity): Boolean {
        val boss = state.entity
        val world = boss.world
        return when (ability.type) {
            AbilityType.SLAM -> {
                val hit = nearbyTargets(boss, ability.radius)
                if (hit.isEmpty()) return false
                world.spawnParticle(Particle.EXPLOSION, boss.location, 3, 1.0, 0.2, 1.0, 0.0)
                (ability.particle ?: Particle.LAVA).let { world.spawnParticle(it, boss.location, 30, ability.radius / 2, 0.2, ability.radius / 2, 0.02, particleData(it)) }
                world.playSound(boss.location, Sound.ENTITY_GENERIC_EXPLODE, 1f, 0.7f)
                hit.forEach { player ->
                    if (ability.damage > 0) hurt(player, ability.damage, boss)
                    val away = player.location.toVector().subtract(boss.location.toVector()).setY(0)
                    val push = (if (away.lengthSquared() < 0.01) Vector(0.0, 0.0, 0.0) else away.normalize().multiply(ability.power * 0.8))
                    player.velocity = push.setY(0.35 + ability.power * 0.35)
                    applyExtras(player, ability)
                }
                true
            }
            AbilityType.FIREBALL -> {
                if (boss.location.distance(target.location) < ability.minRange) return false
                val shots = ability.count.coerceIn(1, 5)
                repeat(shots) { shot ->
                    val aim = target.eyeLocation.toVector().subtract(boss.eyeLocation.toVector()).normalize()
                    if (shots > 1) aim.rotateAroundY(Math.toRadians((shot - (shots - 1) / 2.0) * 8))
                    boss.launchProjectile(SmallFireball::class.java, aim.multiply(1.2))
                }
                world.playSound(boss.location, Sound.ENTITY_BLAZE_SHOOT, 1f, 0.8f)
                true
            }
            AbilityType.AURA -> {
                val hit = nearbyTargets(boss, ability.radius)
                if (hit.isEmpty()) return false
                (ability.particle ?: ability.effect?.let { Particle.WITCH } ?: Particle.FLAME).let { world.spawnParticle(it, boss.location.add(0.0, 1.0, 0.0), 40, ability.radius / 2, 0.6, ability.radius / 2, 0.02, particleData(it)) }
                world.playSound(boss.location, Sound.ENTITY_EVOKER_CAST_SPELL, 1f, 0.6f)
                hit.forEach { player ->
                    applyExtras(player, ability)
                    if (ability.damage > 0) hurt(player, ability.damage, boss)
                }
                true
            }
            // Nothing placed (no room, or a protection plugin blocked them): not used, so no message and no cooldown.
            AbilityType.SUMMON -> summon(state, ability, target, ignoreLimit = false) > 0
            AbilityType.TELEPORT -> teleportBehind(boss, target)
            AbilityType.LIGHTNING -> {
                world.strikeLightningEffect(target.location)
                if (ability.damage > 0) hurt(target, ability.damage, boss)
                applyExtras(target, ability)
                true
            }
            AbilityType.EMPOWER -> {
                val effect = ability.effect!!
                if (boss.hasPotionEffect(effect)) return false
                boss.addPotionEffect(PotionEffect(effect, ability.durationTicks, ability.level - 1, false, true, false))
                (ability.particle ?: Particle.ANGRY_VILLAGER).let { world.spawnParticle(it, boss.location.add(0.0, boss.height, 0.0), 8, 0.4, 0.3, 0.4, 0.0, particleData(it)) }
                world.playSound(boss.location, Sound.ENTITY_RAVAGER_ROAR, 1f, 1.2f)
                true
            }
            AbilityType.CUSTOM -> runSteps(state, ability, target)
        }
    }

    private fun teleportBehind(boss: LivingEntity, target: LivingEntity): Boolean {
        val behind = target.location.clone().subtract(target.location.direction.setY(0).normalize().multiply(2.0))
        if (!Bukkit.isOwnedByCurrentRegion(behind) || !roomFor(boss, behind)) return false
        behind.yaw = target.location.yaw
        boss.world.spawnParticle(Particle.PORTAL, boss.location.add(0.0, 1.0, 0.0), 40, 0.4, 0.8, 0.4, 0.3)
        boss.world.playSound(boss.location, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 0.7f)
        boss.teleportAsync(behind).thenAccept {
            boss.scheduler.run(plugin, {
                boss.world.spawnParticle(Particle.REVERSE_PORTAL, boss.location.add(0.0, 1.0, 0.0), 40, 0.4, 0.8, 0.4, 0.05)
                (boss as? Mob)?.target = target
            }, null)
        }
        return true
    }

    /**
     * A `do:` ability: its steps in order. It's only used (cooldown, message) when a step that does something
     * reaches someone, so an ability that only hits nearby players waits until one is close.
     */
    private fun runSteps(state: BossState, ability: AbilitySpec, target: LivingEntity): Boolean {
        val boss = state.entity
        val world = boss.world
        if (ability.steps.none { it.effectful && (it.targets != StepTargets.NEARBY || nearbyTargets(boss, it.radius).isNotEmpty()) }) return false
        var did = false
        for (step in ability.steps) {
            val hit = when (step.targets) {
                StepTargets.TARGET -> listOf(target)
                StepTargets.NEARBY -> nearbyTargets(boss, step.radius)
                StepTargets.SELF -> listOf(boss)
            }
            when (step.action) {
                StepAction.DAMAGE -> hit.filter { it != boss }.forEach { hurt(it, step.amount, boss); did = true }
                StepAction.HEAL -> hit.forEach { e ->
                    e.health = (e.health + step.amount).coerceAtMost(e.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0); did = true
                }
                StepAction.KNOCKBACK -> hit.filter { it != boss }.forEach { e ->
                    // Negative power pulls them in.
                    val away = e.location.toVector().subtract(boss.location.toVector()).setY(0)
                    val push = if (away.lengthSquared() < 0.01) Vector(0.0, 0.0, 0.0) else away.normalize().multiply(step.amount * 0.8)
                    e.velocity = push.setY(if (step.amount >= 0) 0.35 + step.amount * 0.35 else 0.2)
                    did = true
                }
                StepAction.EFFECT -> hit.forEach { it.addPotionEffect(PotionEffect(step.effect!!, step.durationTicks, step.level - 1)); did = true }
                StepAction.FIRE -> hit.forEach { it.fireTicks = maxOf(it.fireTicks, (step.amount * 20).roundToInt()); did = true }
                StepAction.FREEZE -> hit.forEach { it.freezeTicks = maxOf(it.freezeTicks, it.maxFreezeTicks + (step.amount * 40).roundToInt()); did = true }
                StepAction.LIGHTNING -> hit.forEach { world.strikeLightningEffect(it.location); did = true }
                StepAction.PARTICLE -> hit.forEach { world.spawnParticle(step.particle!!, it.location.add(0.0, it.height / 2, 0.0), step.count, step.spread, step.spread / 2, step.spread, 0.02, particleData(step.particle!!)) }
                StepAction.SOUND -> hit.forEach { world.playSound(it.location, step.sound!!, step.volume, step.pitch) }
                StepAction.PROJECTILE -> {
                    repeat(step.count) { shot ->
                        val aim = target.eyeLocation.toVector().subtract(boss.eyeLocation.toVector()).normalize()
                        if (step.count > 1) aim.rotateAroundY(Math.toRadians((shot - (step.count - 1) / 2.0) * step.spread))
                        val shot = boss.launchProjectile(step.projectile!!, aim.multiply(step.speed))
                        // Fireballs and skulls hurt players but never break or burn blocks (an event island stays whole).
                        shot.addScoreboardTag(STEP_SHOT_TAG)
                        (shot as? org.bukkit.entity.Explosive)?.setIsIncendiary(false)
                    }
                    did = true
                }
                StepAction.SUMMON -> if (summonMobs(state, step.mob!!, step.count, step.maxAlive, step.radius, target, ignoreLimit = false) > 0) did = true
                StepAction.TELEPORT -> if (teleportBehind(boss, target)) did = true
            }
        }
        return did
    }

    /** Spawns up to [AbilitySpec.count] of the summon's profile around the boss and returns how many it placed. */
    private fun summon(state: BossState, ability: AbilitySpec, target: LivingEntity?, ignoreLimit: Boolean): Int =
        summonMobs(state, ability.summon!!, ability.count, ability.maxSummons, ability.radius, target, ignoreLimit)

    /** Spawns up to [count] of [mobKey] within [radius] of the boss (at most [maxAlive] of its summons alive). */
    private fun summonMobs(state: BossState, mobKey: String, count: Int, maxAlive: Int, radius: Double, target: LivingEntity?, ignoreLimit: Boolean): Int {
        val boss = state.entity
        val world = boss.world
        val profile = plugin.profileFor(mobKey) ?: run {
            plugin.logger.warning("${state.profile.key} tries to summon '$mobKey', but there's no mob profile with that name.")
            return 0
        }
        val toSpawn = if (ignoreLimit) count else minOf(count, maxAlive - state.summons.size)
        if (toSpawn <= 0) return 0
        var spawned = 0
        repeat(toSpawn) {
            val spot = summonSpot(boss.location, radius) ?: return@repeat
            val minion = plugin.spawnProfile(profile, spot) { it.addScoreboardTag(MINION_TAG) }
            // Blocked by a protection plugin: it isn't there, so it mustn't fill the summon limit or the event.
            if (!minion.isValid) return@repeat
            world.spawnParticle(Particle.LARGE_SMOKE, spot, 15, 0.3, 0.5, 0.3, 0.01)
            state.summons.add(minion.uniqueId)
            target?.let { (minion as? Mob)?.target = it }
            plugin.adoptMinion(boss, minion)
            spawned++
        }
        if (spawned > 0) world.playSound(boss.location, Sound.ENTITY_EVOKER_PREPARE_SUMMON, 1f, 0.8f)
        return spawned
    }

    /**
     * Ability damage. With `boss-abilities-ignore-armor` it skips armor (Protection, Resistance and difficulty
     * still count): armor shrinks small hits the most, so against netherite a 6-damage ability did almost nothing.
     */
    private fun hurt(target: LivingEntity, amount: Double, boss: LivingEntity) {
        if (!plugin.abilitiesIgnoreArmor) { target.damage(amount, boss); return }
        target.damage(amount, DamageSource.builder(DamageType.MAGIC).withCausingEntity(boss).withDirectEntity(boss).build())
    }

    /** Effect, fire and freezing that slam, aura and lightning put on the players they hit. */
    private fun applyExtras(player: LivingEntity, ability: AbilitySpec) {
        ability.effect?.let { player.addPotionEffect(PotionEffect(it, ability.durationTicks, ability.level - 1)) }
        if (ability.fireSeconds > 0) player.fireTicks = maxOf(player.fireTicks, ability.fireSeconds * 20)
        // Freeze ticks thaw 2 per tick outside powder snow, so this keeps the player fully frozen for about freeze-seconds.
        if (ability.freezeSeconds > 0) player.freezeTicks = maxOf(player.freezeTicks, player.maxFreezeTicks + ability.freezeSeconds * 40)
    }

    /** The boss's current target if it's in range, otherwise the nearest fightable player (or test dummy). */
    private fun target(boss: LivingEntity, range: Double): LivingEntity? {
        val current = (boss as? Mob)?.target?.takeIf { (it is Player && fightable(it)) || SimulationFeature.isDummy(it) }
        if (current != null && current.world == boss.world && current.location.distanceSquared(boss.location) <= range * range) return current
        return nearbyTargets(boss, range).minByOrNull { it.location.distanceSquared(boss.location) }
    }

    /** Players an ability can hit, plus `/femmobs simulate` test dummies. */
    private fun nearbyTargets(boss: LivingEntity, radius: Double): List<LivingEntity> =
        nearbyPlayers(boss, radius) + boss.location.getNearbyLivingEntities(radius) { SimulationFeature.isDummy(it) && !it.isDead }

    private fun nearbyPlayers(boss: LivingEntity, radius: Double, includeSpectators: Boolean = false): List<Player> =
        boss.location.getNearbyPlayers(radius).filter { includeSpectators || fightable(it) }

    private fun fightable(player: Player) = !player.isDead && (player.gameMode == GameMode.SURVIVAL || player.gameMode == GameMode.ADVENTURE)

    private fun summonSpot(center: Location, radius: Double): Location? {
        val random = ThreadLocalRandom.current()
        repeat(8) {
            val angle = random.nextDouble(0.0, Math.PI * 2)
            val distance = random.nextDouble(1.5, radius.coerceAtLeast(2.0))
            val spot = center.clone().add(cos(angle) * distance, 0.0, sin(angle) * distance)
            for (dy in listOf(0, 1, -1, 2)) {
                val candidate = spot.clone().add(0.0, dy.toDouble(), 0.0)
                if (Bukkit.isOwnedByCurrentRegion(candidate) && standable(candidate)) return candidate
            }
        }
        return null
    }

    /**
     * Room for this mob's whole body at [feet]: bosses are scaled up past 2 blocks tall and 1 wide, and used to
     * teleport into spots where they suffocated (low ceilings, next to walls).
     */
    private fun roomFor(mob: LivingEntity, feet: Location): Boolean {
        if (!standable(feet)) return false
        val height = kotlin.math.ceil(mob.height).toInt().coerceAtLeast(2)
        val half = mob.width / 2
        val world = feet.world
        for (x in kotlin.math.floor(feet.x - half).toInt()..kotlin.math.floor(feet.x + half).toInt())
            for (z in kotlin.math.floor(feet.z - half).toInt()..kotlin.math.floor(feet.z + half).toInt())
                for (dy in 0 until height) {
                    val block = world.getBlockAt(x, feet.blockY + dy, z)
                    if (!block.isPassable || block.isLiquid) return false
                }
        return true
    }

    private fun standable(feet: Location): Boolean {
        val below = feet.clone().add(0.0, -1.0, 0.0).block
        return below.type.isSolid && feet.block.isPassable && !feet.block.isLiquid && feet.clone().add(0.0, 1.0, 0.0).block.isPassable
    }

    // ---------------------------------------------------------------- glow colors

    /** Colored glow needs a scoreboard team. Folia has no scoreboard API, so there it stays white. */
    private fun glowTeam(entity: LivingEntity, color: NamedTextColor) {
        runCatching {
            val board = Bukkit.getScoreboardManager().mainScoreboard
            val name = "femmobs_glow_$color".take(64)
            val team = board.getTeam(name) ?: board.registerNewTeam(name).also { it.color(color) }
            team.addEntity(entity)
        }.onFailure { plugin.logger.fine("Colored glow unavailable: ${it.message}") }
    }

    /** Removes a dead or removed mob from its glow team so the scoreboard doesn't fill up with old entries. */
    fun releaseGlow(entity: Entity) {
        if (entity.scoreboardTags.none { it.startsWith(PROFILE_TAG_PREFIX) }) return
        runCatching { Bukkit.getScoreboardManager().mainScoreboard.getEntityTeam(entity)?.takeIf { it.name.startsWith("femmobs_glow_") }?.removeEntity(entity) }
    }

    companion object {
        const val TICK_INTERVAL = 10L
        /** Ticks (half seconds) an `at-health` wave keeps trying to place a mob before it's skipped. */
        const val WAVE_TRIES = 6
        const val MINION_TAG = "femmobs.minion"
        /** Projectiles from `do:` steps: their explosions don't break blocks. */
        const val STEP_SHOT_TAG = "femmobs.step_shot"
        /** Every profile mob carries this plus its profile key, so bosses can be restored after a chunk reload. */
        const val PROFILE_TAG_PREFIX = "femmobs.profile."
        /** True while a boss ability runs, so damage it deals can be told apart from melee. */
        val inAbility: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    }
}
