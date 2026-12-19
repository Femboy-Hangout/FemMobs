package dev.femmobs

import com.mojang.brigadier.builder.LiteralArgumentBuilder
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.event.player.PlayerNameEntityEvent
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.command.CommandSender
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.entity.Ageable
import org.bukkit.entity.Animals
import org.bukkit.entity.EntityType
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mob
import org.bukkit.entity.Sheep
import org.bukkit.entity.Slime
import org.bukkit.entity.Tameable
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.persistence.PersistentDataType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Where a stackable mob came from; each has its own biggest stack size. */
enum class StackSource { NATURAL, SPAWNER, STRUCTURE }

class StackSettings(
    val enabled: Boolean,
    val mergeRadius: Double,
    val checkIntervalSeconds: Int,
    val maxStack: Map<StackSource, Int>,
    val ignoredTypes: Set<EntityType>,
    /** false: the count only shows when looking at the mob (an always-visible name shows through walls). */
    val nameAlwaysVisible: Boolean,
    /** false: farm animals (anything breedable) never stack, so players can breed them. */
    val stackAnimals: Boolean = false,
    /** Lowercase world names where mobs stack; empty = every world. */
    val worlds: Set<String> = emptySet(),
) {
    fun max(source: StackSource) = maxStack[source] ?: 1
}

fun loadStackSettings(section: ConfigurationSection?): StackSettings {
    val path = "mob-stacking"
    val ignored = (section?.getStringList("ignore-types") ?: emptyList()).map { name ->
        runCatching { EntityType.valueOf(name.uppercase()) }.getOrElse { throw IllegalArgumentException("Unknown entity type '$name' in $path.ignore-types") }
    }.toSet()
    return StackSettings(
        enabled = section?.getBoolean("enabled", false) ?: false,
        mergeRadius = (section?.getDouble("merge-radius", 5.0) ?: 5.0).coerceIn(1.0, 16.0),
        checkIntervalSeconds = (section?.getInt("check-interval-seconds", 10) ?: 10).coerceIn(0, 600),
        maxStack = StackSource.entries.associateWith { source ->
            (section?.getInt("max-stack.${source.name.lowercase()}", DEFAULT_MAX.getValue(source)) ?: DEFAULT_MAX.getValue(source)).coerceIn(1, 500)
        },
        ignoredTypes = ignored,
        nameAlwaysVisible = section?.getBoolean("name-always-visible", false) ?: false,
        stackAnimals = section?.getBoolean("stack-animals", false) ?: false,
        worlds = (section?.getStringList("worlds") ?: emptyList()).map { it.lowercase() }.toSet(),
    )
}

private val DEFAULT_MAX = mapOf(StackSource.NATURAL to 4, StackSource.SPAWNER to 30, StackSource.STRUCTURE to 5)

/**
 * Merges mobs of the same kind that are close together into one mob with a count ("x5 Zombie"), so the server
 * ticks fewer entities. Killing a stack kills one mob and leaves the rest standing. Only mobs from natural
 * spawning, spawners and structure respawns stack; event mobs, bosses, named, tamed and leashed mobs never do.
 * The count lives in the mob's persistent data, so stacks survive chunk unloads and restarts.
 */
class StackFeature(private val plugin: FemMobsPlugin) : Listener {
    private val sizeKey = NamespacedKey(plugin, "stack")
    private val sourceKey = NamespacedKey(plugin, "stack_source")
    private val mini = MiniMessage.miniMessage()
    @Volatile private var task: ScheduledTask? = null
    /** Mobs standing up for the rest of a stack right now; protection plugins may not block them (see [onRestSpawn]). */
    private val standingUp = ConcurrentHashMap.newKeySet<UUID>()

    private val settings: StackSettings get() = plugin.stackSettings

    fun applySettings() {
        task?.cancel()
        task = null
        val s = settings
        if (!s.enabled || s.checkIntervalSeconds <= 0) return
        val ticks = s.checkIntervalSeconds * 20L
        task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { sweep() }, ticks, ticks)
    }

    fun shutdown() { task?.cancel() }

    fun sizeOf(entity: LivingEntity): Int = entity.persistentDataContainer.get(sizeKey, PersistentDataType.INTEGER) ?: 1

    private fun sourceOf(entity: LivingEntity): StackSource? {
        entity.persistentDataContainer.get(sourceKey, PersistentDataType.STRING)?.let { saved ->
            return runCatching { StackSource.valueOf(saved) }.getOrNull()
        }
        if (StructureFeature.TAG in entity.scoreboardTags) return StackSource.STRUCTURE
        return sourceOf(entity.entitySpawnReason)
    }

    private fun sourceOf(reason: SpawnReason?): StackSource? = when (reason) {
        SpawnReason.NATURAL -> StackSource.NATURAL
        SpawnReason.SPAWNER -> StackSource.SPAWNER
        else -> null
    }

    /** True for mobs that may join or take in a stack. [source] is known for mobs that are still spawning. */
    private fun canStack(entity: LivingEntity, source: StackSource?): Boolean {
        val s = settings
        if (!s.enabled || entity !is Mob || entity.type in s.ignoredTypes) return false
        if (s.worlds.isNotEmpty() && entity.world.name.lowercase() !in s.worlds) return false
        if (entity is Animals && !s.stackAnimals) return false
        if (source == null || s.max(source) <= 1) return false
        if (entity.isLeashed || entity.isInsideVehicle || entity.passengers.isNotEmpty()) return false
        if ((entity as? Tameable)?.isTamed == true) return false
        val tags = entity.scoreboardTags
        // Event mobs (and anything a FemMobs event owns) never stack.
        if (tags.any { it.startsWith(FemMobsPlugin.RUN_TAG_PREFIX) || it.startsWith("femmobs.event.") || it == FemMobsPlugin.FREE_SPAWN_TAG || it == InstanceFeature.TAG }) return false
        val profile = plugin.profileOf(entity)
        if (profile?.boss != null) return false
        if (profile != null && StructureFeature.TAG !in tags) return false
        // A name from a name tag or another plugin: leave it alone. Our own stack names are fine.
        if (entity.customName() != null && profile == null && !entity.persistentDataContainer.has(sizeKey)) return false
        return true
    }

    /** Mobs only stack with the same kind: type, source, age, size, color, profile and structure type. */
    private fun kindOf(entity: LivingEntity, source: StackSource): String = buildString {
        append(entity.type.name).append('|').append(source.name)
        (entity as? Ageable)?.let { append(if (it.isAdult) "|adult" else "|baby") }
        (entity as? Slime)?.let { append("|size").append(it.size) }
        (entity as? Sheep)?.let { append('|').append(it.color) }
        entity.scoreboardTags.filter { it.startsWith(BossFeature.PROFILE_TAG_PREFIX) || it.startsWith(StructureFeature.TYPE_TAG_PREFIX) }
            .sorted().forEach { append('|').append(it) }
    }

    private fun setSize(entity: LivingEntity, size: Int, source: StackSource) {
        val data = entity.persistentDataContainer
        data.set(sourceKey, PersistentDataType.STRING, source.name)
        data.set(sizeKey, PersistentDataType.INTEGER, size)
        val profile = plugin.profileOf(entity)
        if (size <= 1) {
            if (profile != null) { entity.customName(Component.text(profile.name, profile.nameColor)); entity.isCustomNameVisible = profile.nameVisible }
            else { entity.customName(null); entity.isCustomNameVisible = false }
            return
        }
        val base = if (profile != null) Component.text(profile.name, profile.nameColor) else Component.translatable(entity.type.translationKey())
        entity.customName(mini.deserialize(plugin.chat.stackName, Placeholder.unparsed("count", size.toString()), Placeholder.component("mob", base)))
        // Minecraft draws always-visible names through blocks; by default the count only shows when looking at the stack.
        entity.isCustomNameVisible = settings.nameAlwaysVisible
    }

    /** Moves as much of [from] into [into] as fits. Both must be on this thread. */
    private fun merge(from: LivingEntity, into: LivingEntity, source: StackSource) {
        val max = settings.max(source)
        val moved = minOf(sizeOf(from), max - sizeOf(into))
        if (moved <= 0) return
        plugin.structures.onMerged(from.uniqueId, into.uniqueId, moved)
        setSize(into, sizeOf(into) + moved, source)
        val left = sizeOf(from) - moved
        if (left > 0) setSize(from, left, source) else from.remove()
    }

    private fun nearbyStack(entity: LivingEntity, source: StackSource): LivingEntity? {
        val kind = kindOf(entity, source)
        val max = settings.max(source)
        val radius = settings.mergeRadius
        return entity.location.getNearbyLivingEntities(radius).firstOrNull { other ->
            other !== entity && other.isValid && Bukkit.isOwnedByCurrentRegion(other) &&
                sourceOf(other) == source && canStack(other, source) && sizeOf(other) < max && kindOf(other, source) == kind
        }
    }

    // ---------------------------------------------------------------- hooks

    /** New natural or spawner mobs join a stack nearby instead of adding an entity. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onSpawn(event: CreatureSpawnEvent) {
        val source = sourceOf(event.spawnReason) ?: return
        val entity = event.entity
        if (!canStack(entity, source)) return
        val target = nearbyStack(entity, source) ?: return
        setSize(target, sizeOf(target) + 1, source)
        event.isCancelled = true
    }

    /** A structure mob that just spawned joins a stack nearby, if there is one. */
    fun mergeNew(entity: LivingEntity) {
        val source = sourceOf(entity) ?: return
        if (!canStack(entity, source)) return
        nearbyStack(entity, source)?.let { merge(entity, it, source) }
    }

    /**
     * A stacked mob died: the rest of the stack stands up in its place, with the same tags and settings.
     * Returns the new mob and its stack size, or null when it wasn't a stack. Runs on the mob's thread.
     */
    fun onDeath(entity: LivingEntity): Pair<LivingEntity, Int>? {
        val size = sizeOf(entity)
        if (size <= 1) return null
        val source = sourceOf(entity) ?: StackSource.NATURAL
        val left = size - 1
        entity.persistentDataContainer.remove(sizeKey)
        val profile = plugin.profileOf(entity)
        var nextId: UUID? = null
        fun copy(next: LivingEntity) {
            nextId = next.uniqueId
            standingUp += next.uniqueId
            entity.scoreboardTags.forEach(next::addScoreboardTag)
            next.isPersistent = entity.isPersistent
            next.removeWhenFarAway = entity.removeWhenFarAway
            // The profile sets its own glow; the rest of the stack keeps what this one had (structure mobs don't glow).
            next.isGlowing = entity.isGlowing
            (entity as? Ageable)?.let { old -> (next as? Ageable)?.let { if (old.isAdult) it.setAdult() else it.setBaby() } }
            (entity as? Slime)?.let { old -> (next as? Slime)?.size = old.size }
            (entity as? Sheep)?.let { old -> (next as? Sheep)?.color = old.color }
            setSize(next, left, source)
        }
        return try {
            val next = if (profile != null) plugin.spawnProfile(profile, entity.location) { copy(it) }
            else {
                @Suppress("UNCHECKED_CAST")
                entity.world.spawn(entity.location, entity.type.entityClass as Class<LivingEntity>, true) { copy(it) }
            }
            if (!next.isValid) {
                plugin.logger.warning("Couldn't stand up the rest of a ${entity.type} stack ($left left): another plugin blocked it.")
                return null
            }
            next to left
        } catch (failure: Throwable) {
            plugin.logger.warning("Couldn't stand up the rest of a ${entity.type} stack: ${failure.message}")
            null
        } finally {
            nextId?.let { standingUp.remove(it) }
        }
    }

    /**
     * The rest of a stack was already standing there, so it may come back even where protection plugins (Lands,
     * WorldGuard, spawn plugins) block mob spawning. Only mobs [onDeath] is spawning right now are let through.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onRestSpawn(event: CreatureSpawnEvent) {
        if (event.isCancelled && event.entity.uniqueId in standingUp) event.isCancelled = false
    }

    /** A name tag on a stack would hide its count and keep it from despawning; name single mobs instead. */
    @EventHandler(ignoreCancelled = true)
    fun onName(event: PlayerNameEntityEvent) {
        if (sizeOf(event.entity) > 1) {
            event.isCancelled = true
            event.player.reply("stacking.rename-refused", tone = Msg.Tone.ERROR)
        }
    }

    /** A player right-clicks a stacked animal (to breed, shear, milk, ...): it splits up first. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onAnimalClick(event: PlayerInteractEntityEvent) {
        val animal = event.rightClicked as? Animals ?: return
        if (!settings.stackAnimals && sizeOf(animal) > 1) unstack(animal)
    }

    /** Animal stacks that couldn't split (another plugin blocked the copies), so the warning shows once. */
    private val splitBlocked = ConcurrentHashMap.newKeySet<UUID>()

    /**
     * Splits a stacked animal back into single animals where it stands (stacks made before animals stopped
     * stacking, or with `stack-animals` turned off later). The copies are made first and the count only drops by
     * the ones that really exist, so an animal is never lost: whatever couldn't be made stays in the stack. Every
     * animal from a split is kept from despawning, like a bred animal. Runs on the animal's thread.
     */
    private fun unstack(animal: LivingEntity) {
        val size = sizeOf(animal)
        if (size <= 1) return
        val source = sourceOf(animal) ?: StackSource.NATURAL
        var made = 0
        for (n in 1 until size) {
            val copy = try {
                @Suppress("UNCHECKED_CAST")
                animal.world.spawn(animal.location, animal.type.entityClass as Class<LivingEntity>, false) { next ->
                    // They were already standing here, so protection plugins may not block them (see onRestSpawn).
                    standingUp += next.uniqueId
                    next.isPersistent = true
                    next.removeWhenFarAway = false
                    (animal as? Ageable)?.let { old -> (next as? Ageable)?.let { if (old.isAdult) it.setAdult() else it.setBaby() } }
                    (animal as? Sheep)?.let { old -> (next as? Sheep)?.color = old.color }
                }
            } catch (failure: Throwable) {
                plugin.logger.warning("Couldn't split a ${animal.type} stack at ${where(animal)}: ${failure.message}")
                null
            }
            copy?.let { standingUp.remove(it.uniqueId) }
            if (copy == null || !copy.isValid) break
            made++
        }
        animal.isPersistent = true
        animal.removeWhenFarAway = false
        val left = size - made
        if (left <= 1) {
            setSize(animal, 1, source)
            animal.persistentDataContainer.remove(sizeKey)
            splitBlocked.remove(animal.uniqueId)
        } else {
            setSize(animal, left, source)
            if (splitBlocked.add(animal.uniqueId)) plugin.logger.warning("Couldn't split a ${animal.type} stack at ${where(animal)} " +
                "(another plugin blocked the new animals): $made split off, $left stay stacked so none are lost. It tries again later.")
        }
    }

    private fun where(entity: LivingEntity) = "${entity.world.name} ${entity.location.blockX} ${entity.location.blockY} ${entity.location.blockZ}"

    // ---------------------------------------------------------------- merging mobs that walked together

    private fun sweep() {
        if (!settings.enabled) return
        Bukkit.getOnlinePlayers().forEach { player -> player.scheduler.run(plugin, { sweepNear(player) }, null) }
    }

    /** Runs on the player's thread. Two players close together share a region, so they never race here. */
    private fun sweepNear(player: org.bukkit.entity.Player) {
        val radius2 = settings.mergeRadius * settings.mergeRadius
        val mobs = try {
            player.getNearbyEntities(SWEEP_RANGE, SWEEP_RANGE / 2, SWEEP_RANGE).asSequence()
                .filterIsInstance<Mob>().filter { it.isValid && Bukkit.isOwnedByCurrentRegion(it) }.take(SWEEP_LIMIT).toList()
        } catch (e: IllegalStateException) { return }
        val visible = settings.nameAlwaysVisible
        mobs.forEach { mob -> if (sizeOf(mob) > 1 && mob.isCustomNameVisible != visible) mob.isCustomNameVisible = visible }
        if (!settings.stackAnimals) mobs.forEach { mob -> if (mob is Animals && sizeOf(mob) > 1) unstack(mob) }
        mobs.mapNotNull { mob -> sourceOf(mob)?.takeIf { canStack(mob, it) }?.let { Triple(mob, it, kindOf(mob, it)) } }
            .groupBy { it.third }.values.filter { it.size > 1 }.forEach { group ->
                val sorted = group.sortedByDescending { sizeOf(it.first) }
                for ((i, a) in sorted.withIndex()) {
                    val (into, source) = a
                    if (!into.isValid) continue
                    for (b in sorted.subList(i + 1, sorted.size)) {
                        val from = b.first
                        if (!from.isValid || sizeOf(into) >= settings.max(source)) continue
                        if (from.location.distanceSquared(into.location) <= radius2) merge(from, into, source)
                    }
                }
            }
    }

    // ---------------------------------------------------------------- commands

    fun command(): LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("stacking")
        .executes { ctx -> status(ctx.source.sender); 1 }
        .then(Commands.literal("toggle").executes { ctx -> toggle(ctx.source.sender); 1 })

    fun toggle(sender: CommandSender) {
        val on = !settings.enabled
        plugin.setConfigValue(sender, "mob-stacking.enabled", on, Msg.text(if (on) "admin.stacking.turned-on" else "admin.stacking.turned-off"))
    }

    private fun status(sender: CommandSender) {
        val s = settings
        sender.sendMessage(Msg.text("admin.stacking.title", "state" to onOffText(s.enabled), tone = if (s.enabled) Msg.Tone.SUCCESS else Msg.Tone.MUTED))
        sender.sendMessage(Msg.detailText("admin.stacking.limits", "radius" to s.mergeRadius, "natural" to s.max(StackSource.NATURAL),
            "spawners" to s.max(StackSource.SPAWNER), "structures" to s.max(StackSource.STRUCTURE)))
        sender.sendMessage(if (s.checkIntervalSeconds > 0) Msg.detailText("admin.stacking.merges-every", "seconds" to s.checkIntervalSeconds)
            else Msg.detailText("admin.stacking.merges-new-only"))
        sender.sendMessage(Msg.commandText("/stacking toggle", "admin.stacking.toggle"))
    }

    private companion object {
        val SWEEP_RANGE: Double get() = Tuning.current.stackingSweepRange
        val SWEEP_LIMIT: Int get() = Tuning.current.stackingSweepLimit
    }
}
