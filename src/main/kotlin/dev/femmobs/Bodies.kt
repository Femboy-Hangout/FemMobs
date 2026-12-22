package dev.femmobs

import io.papermc.paper.datacomponent.item.ResolvableProfile
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Registry
import org.bukkit.Tag
import org.bukkit.attribute.Attribute
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mannequin
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.profile.PlayerTextures
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Player-style bodies for humanoid FemMobs (`body:` on a mob profile, `mob-bodies.enabled` in config.yml). The real
 * mob keeps its AI, stats, drops and boss logic but is hidden from players; a Mannequin wearing the body's skin (a
 * texture in the resource pack) and the mob's gear stands in its place, following it every tick. It swings when the
 * mob attacks, draws its bow, flashes when the mob is hurt, dies with it, and passes every hit a player lands on it
 * to the real mob (adding back Smite, which only counts against undead targets).
 *
 * Threading: each body is moved from its mob's own entity task; a body is removed from its own thread.
 */
class BodyFeature(private val plugin: FemMobsPlugin) : Listener {
    private class Body(val mob: LivingEntity, val mannequin: Mannequin, val spec: BodySpec) {
        var task: ScheduledTask? = null
        var ticks = 0
    }

    /** Mob id -> its body, and body id -> its mob. */
    private val bodies = ConcurrentHashMap<UUID, Body>()
    private val mobOfBody = ConcurrentHashMap<UUID, UUID>()
    /** Mobs with an aura -> its task. */
    private val auras = ConcurrentHashMap<UUID, ScheduledTask>()
    @Volatile var enabled = false
        private set

    fun applySettings(enabled: Boolean) {
        this.enabled = enabled
        if (!enabled) bodies.values.toList().forEach { body -> body.mob.scheduler.run(plugin, { detach(body.mob, dying = false) }, null) }
    }

    /** Plugin stopping: no new tasks can be scheduled, so everything is undone right here. */
    fun shutdown() {
        bodies.values.toList().forEach { body ->
            body.task?.cancel()
            runCatching { body.mannequin.remove() }
            runCatching { if (body.mob.isValid) body.mob.isVisibleByDefault = true }
        }
        bodies.clear()
        mobOfBody.clear()
        auras.values.forEach { it.cancel() }
        auras.clear()
    }

    fun isBody(entity: Entity): Boolean = mobOfBody.containsKey(entity.uniqueId) || BODY_TAG in entity.scoreboardTags

    /** On the mob's own thread, right after it spawned or its chunk loaded. */
    fun attach(mob: LivingEntity, profile: MobProfile) {
        profile.aura?.let { startAura(mob, it) }
        val spec = profile.body ?: return
        if (!enabled || mob.isDead || bodies.containsKey(mob.uniqueId)) return
        val mannequin = mob.world.spawn(mob.location, Mannequin::class.java) { m ->
            m.profile = ResolvableProfile.resolvableProfile().skinPatch { patch ->
                patch.body(spec.skin)
                patch.model(if (spec.slim) PlayerTextures.SkinModel.SLIM else PlayerTextures.SkinModel.CLASSIC)
            }.build()
            m.isPersistent = false
            m.isImmovable = true
            m.setGravity(false)
            m.isSilent = true
            m.description = null
            m.addScoreboardTag(BODY_TAG)
            m.customName(mob.customName())
            m.isCustomNameVisible = mob.isCustomNameVisible
            m.isGlowing = mob.isGlowing
            copyEquipment(mob, m)
            m.getAttribute(Attribute.SCALE)?.baseValue = (mob.getAttribute(Attribute.SCALE)?.value ?: 1.0) * spec.scale
        }
        val body = Body(mob, mannequin, spec)
        bodies[mob.uniqueId] = body
        mobOfBody[mannequin.uniqueId] = mob.uniqueId
        // The same coloured glow as the mob (its glow team).
        runCatching { Bukkit.getScoreboardManager().mainScoreboard.getEntityTeam(mob)?.addEntity(mannequin) }
        mob.isVisibleByDefault = false
        body.task = mob.scheduler.runAtFixedRate(plugin, { follow(body) }, { detach(mob, dying = false) }, 1L, 1L)
    }

    /** Every tick on the mob's thread: the body stands where the mob stands and does what it does. */
    private fun follow(body: Body) {
        val mob = body.mob
        val m = body.mannequin
        if (!m.isValid) { detach(mob, dying = false); return }
        body.ticks++
        val to = mob.location
        if (m.world != to.world || m.location.distanceSquared(to) > 1.0E-4 || m.location.yaw != to.yaw || m.location.pitch != to.pitch) {
            if (Bukkit.isOwnedByCurrentRegion(m) && m.world == to.world) m.teleport(to) else m.teleportAsync(to)
        }
        m.setBodyYaw(mob.bodyYaw)
        // Drawing a bow (or any item in use) shows as the body using it.
        if (mob.hasActiveItem() && !m.hasActiveItem()) m.startUsingItem(mob.activeItemHand)
        else if (!mob.hasActiveItem() && m.hasActiveItem()) m.clearActiveItem()
        m.isVisualFire = mob.fireTicks > 0
        m.isInvisible = mob.isInvisible || mob.hasPotionEffect(org.bukkit.potion.PotionEffectType.INVISIBILITY)
        if (body.ticks % 5 == 0) {
            if (m.customName() != mob.customName()) m.customName(mob.customName())
            m.isCustomNameVisible = mob.isCustomNameVisible
            m.isGlowing = mob.isGlowing
            val scale = (mob.getAttribute(Attribute.SCALE)?.value ?: 1.0) * body.spec.scale
            m.getAttribute(Attribute.SCALE)?.let { if (it.baseValue != scale) it.baseValue = scale }
        }
        if (body.ticks % 20 == 0) copyEquipment(mob, m)
    }

    private fun copyEquipment(from: LivingEntity, to: Mannequin) {
        val source = from.equipment ?: return
        val target = to.equipment
        for (slot in SLOTS) {
            val item = source.getItem(slot)
            // (Its drops are cleared when it dies: a Mannequin has no drop chances.)
            if (target.getItem(slot) != item) target.setItem(slot, item.clone())
        }
    }

    /** Removes the body and shows the real mob again (unless it's dying: then the body plays the death). */
    private fun detach(mob: LivingEntity, dying: Boolean) {
        val body = bodies.remove(mob.uniqueId) ?: return
        body.task?.cancel()
        mobOfBody.remove(body.mannequin.uniqueId)
        val m = body.mannequin
        m.scheduler.run(plugin, {
            if (dying && m.isValid) {
                m.health = 0.0 // the death animation; its drops are cleared in onBodyDeath
            } else m.remove()
        }, null)
        if (!dying && mob.isValid) mob.isVisibleByDefault = true
    }

    private fun startAura(mob: LivingEntity, aura: AuraSpec) {
        if (auras.containsKey(mob.uniqueId)) return
        val task = mob.scheduler.runAtFixedRate(plugin, {
            val at = mob.location.add(0.0, aura.height * (mob.getAttribute(Attribute.SCALE)?.value ?: 1.0), 0.0)
            aura.particles.forEach { particle ->
                runCatching { mob.world.spawnParticle(particle, at, aura.count, aura.spread, aura.spread, aura.spread, 0.01, particleData(particle)) }
            }
        }, { auras.remove(mob.uniqueId) }, 1L, aura.everyTicks.toLong()) ?: return
        auras[mob.uniqueId] = task
    }

    // ---------------------------------------------------------------- what happens to the mob shows on the body

    /** The mob died: the body plays the death. From the plugin's death listener. */
    fun onMobDeath(mob: LivingEntity) {
        auras.remove(mob.uniqueId)?.cancel()
        if (bodies.containsKey(mob.uniqueId)) detach(mob, dying = true)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMobHurt(event: EntityDamageEvent) {
        val body = bodies[event.entity.uniqueId] ?: return
        if (event.finalDamage <= 0.0) return
        val m = body.mannequin
        m.scheduler.run(plugin, { m.playHurtAnimation(0f) }, null)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMobAttack(event: EntityDamageByEntityEvent) {
        val body = bodies[event.damager.uniqueId] ?: return
        val m = body.mannequin
        m.scheduler.run(plugin, { m.swingMainHand() }, null)
    }

    // ---------------------------------------------------------------- the body itself

    /**
     * Hits on a body go to its mob: a player's melee hit or a player's projectile. Everything else (fire, falling,
     * explosions, other mobs) is ignored; the mob, standing in the same spot, takes those itself.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    fun onBodyDamaged(event: EntityDamageEvent) {
        val mobId = mobOfBody[event.entity.uniqueId] ?: run {
            if (BODY_TAG in event.entity.scoreboardTags) event.isCancelled = true
            return
        }
        event.isCancelled = true
        if (event !is EntityDamageByEntityEvent) return
        val damager = event.damager
        val attacker = (damager as? Projectile)?.shooter as? Player ?: damager as? Player ?: return
        val mob = bodies[mobId]?.mob ?: return
        var damage = event.damage
        // Smite counts against undead only, and the body isn't: add it back for an undead mob.
        if (damager is Player && Tag.ENTITY_TYPES_SENSITIVE_TO_SMITE.isTagged(mob.type)) {
            val smite = Registry.ENCHANTMENT.get(org.bukkit.NamespacedKey.minecraft("smite"))
            val level = smite?.let { attacker.inventory.itemInMainHand.getEnchantmentLevel(it) } ?: 0
            if (level > 0) damage += 2.5 * level
        }
        val fire = Registry.ENCHANTMENT.get(org.bukkit.NamespacedKey.minecraft("fire_aspect"))
            ?.let { if (damager is Player) attacker.inventory.itemInMainHand.getEnchantmentLevel(it) else 0 } ?: 0
        if (damager is Projectile) damager.remove()
        mob.scheduler.run(plugin, {
            if (mob.isDead) return@run
            mob.damage(damage, attacker)
            if (fire > 0) mob.fireTicks = maxOf(mob.fireTicks, 80 * fire)
            if (damager is Projectile && damager.fireTicks > 0) mob.fireTicks = maxOf(mob.fireTicks, 100)
        }, null)
    }

    /** A body's death leaves nothing behind (its gear is a copy). */
    @EventHandler(priority = EventPriority.LOWEST)
    fun onBodyDeath(event: EntityDeathEvent) {
        if (!isBody(event.entity)) return
        event.drops.clear()
        event.droppedExp = 0
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onBodyInteract(event: PlayerInteractEntityEvent) {
        if (isBody(event.rightClicked)) event.isCancelled = true
    }

    companion object {
        const val BODY_TAG = "femmobs.body"
        private val SLOTS = listOf(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND, EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)
    }
}
