package dev.femmobs

import net.kyori.adventure.text.Component
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.registry.RegistryAccess
import io.papermc.paper.registry.RegistryKey
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Tag
import org.bukkit.World
import org.bukkit.command.CommandSender
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mob
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.logging.Level
import kotlin.math.ceil
import kotlin.math.floor

/** One roster entry of a structure type: a FemMobs profile, or a plain vanilla mob. */
class StructureMob(val key: String, val profile: MobProfile?, val type: EntityType?, val weight: Int)

class StructureType(
    val key: String,
    val name: String,
    val enabled: Boolean,
    /** Minecraft structure ids, e.g. minecraft:mansion. */
    val structures: Set<NamespacedKey>,
    val cooldownMinutes: Long,
    /** Mobs a visit has in total; the structure counts as cleared after [clearPercent] of them died. */
    val mobsPerClear: Int,
    val maxAlive: Int,
    val extraPerPlayer: Int,
    val clearPercent: Int,
    val mobs: List<StructureMob>,
    /** Mobs spawn in open water (2x2x2) instead of on dry floor: ocean monuments and their elder guardians. */
    val inWater: Boolean,
) {
    val killsToClear: Int get() = ceil(mobsPerClear * clearPercent / 100.0).toInt().coerceIn(1, mobsPerClear)

    fun pick(): StructureMob {
        var roll = ThreadLocalRandom.current().nextInt(mobs.sumOf { it.weight })
        for (mob in mobs) { roll -= mob.weight; if (roll < 0) return mob }
        return mobs.last()
    }
}

class StructureSettings(
    val enabled: Boolean,
    val checkIntervalSeconds: Int,
    val maxMobsTotal: Int,
    val spawnPerCheck: Int,
    val minSpawnDistance: Double,
    val maxSpawnDistance: Double,
    val despawnAfterEmptySeconds: Int,
    val minTps: Double,
    /** false: structure mobs don't glow, even FemMobs profiles that glow in events (finding them is the point). */
    val glowing: Boolean,
    val types: Map<String, StructureType>,
    /** Lowercase world names where structure mobs come back; empty = every world. */
    val worlds: Set<String> = emptySet(),
) {
    /** Structure id to the type that uses it (enabled types only). */
    val byStructure: Map<NamespacedKey, StructureType> =
        types.values.filter { it.enabled }.flatMap { type -> type.structures.map { it to type } }.toMap()
}

fun loadStructureSettings(section: ConfigurationSection?, profiles: Map<String, MobProfile>, warn: (String) -> Unit = {}): StructureSettings {
    val path = "structures"
    val registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE)
    val types = LinkedHashMap<String, StructureType>()
    section?.getConfigurationSection("types")?.getKeys(false)?.forEach { rawKey ->
        val key = rawKey.lowercase()
        val at = "$path.types.$rawKey"
        val type = section.getConfigurationSection("types.$rawKey") ?: throw IllegalArgumentException("$at must be a section")
        val ids = type.getStringList("structures").ifEmpty { listOf(rawKey) }.map { id ->
            val namespaced = NamespacedKey.fromString(id.lowercase()) ?: throw IllegalArgumentException("Invalid structure id '$id' in $at.structures")
            requireNotNull(registry.get(namespaced)) { "Unknown structure '$id' in $at.structures (use ids like minecraft:mansion)" }
            namespaced
        }.toSet()
        val listed = type.getConfigurationSection("mobs")?.getKeys(false)?.size ?: 0
        val mobs = type.getConfigurationSection("mobs")?.getKeys(false)?.mapNotNull { mobKey ->
            val weight = type.getInt("mobs.$mobKey")
            require(weight > 0) { "$at.mobs.$mobKey must be a chance above 0" }
            val profile = profiles[mobKey] ?: profiles.values.firstOrNull { it.key.equals(mobKey, true) }
            val entityType = if (profile != null) null else runCatching { EntityType.valueOf(mobKey.uppercase()) }.getOrNull()
                ?.takeIf { it.isSpawnable && it.entityClass?.let { c -> Mob::class.java.isAssignableFrom(c) } == true }
            if (profile == null && entityType == null) {
                // Removed from mobs/ (or a typo): left out, so the rest of the structure type still works.
                warn("$at.mobs.$mobKey is neither a mob profile in mobs/ nor a vanilla mob type, left out")
                return@mapNotNull null
            }
            StructureMob(mobKey, profile, entityType, weight)
        } ?: emptyList()
        if (mobs.isEmpty() && listed > 0) { warn("$at: none of its mobs exist, so this structure type is off"); return@forEach }
        require(mobs.isNotEmpty()) { "$at.mobs needs at least one mob" }
        val mobsPerClear = type.getInt("mobs-per-clear", 20)
        require(mobsPerClear in 1..500) { "$at.mobs-per-clear must be between 1 and 500" }
        types[key] = StructureType(
            key = key,
            name = type.getString("name", key)!!,
            enabled = type.getBoolean("enabled", true),
            structures = ids,
            cooldownMinutes = type.getLong("cooldown-minutes", 45).coerceIn(1, 10_080),
            mobsPerClear = mobsPerClear,
            maxAlive = type.getInt("max-alive", 10).coerceIn(1, 100),
            extraPerPlayer = type.getInt("extra-per-player", 2).coerceIn(0, 50),
            clearPercent = type.getInt("clear-percent", 80).coerceIn(1, 100),
            mobs = mobs,
            inWater = type.getBoolean("spawn-in-water", false),
        )
    }
    val minDistance = (section?.getDouble("min-spawn-distance", 10.0) ?: 10.0).coerceIn(4.0, 64.0)
    return StructureSettings(
        enabled = section?.getBoolean("enabled", false) ?: false,
        checkIntervalSeconds = (section?.getInt("check-interval-seconds", 8) ?: 8).coerceIn(2, 120),
        maxMobsTotal = (section?.getInt("max-mobs-total", 80) ?: 80).coerceIn(1, 1000),
        spawnPerCheck = (section?.getInt("spawn-per-check", 3) ?: 3).coerceIn(1, 20),
        minSpawnDistance = minDistance,
        maxSpawnDistance = (section?.getDouble("max-spawn-distance", 40.0) ?: 40.0).coerceIn(minDistance + 4, 96.0),
        despawnAfterEmptySeconds = (section?.getInt("despawn-after-empty-seconds", 120) ?: 120).coerceIn(10, 3600),
        minTps = (section?.getDouble("min-tps", 17.0) ?: 17.0).coerceIn(0.0, 20.0),
        glowing = section?.getBoolean("glowing", false) ?: false,
        types = types,
        worlds = (section?.getStringList("worlds") ?: emptyList()).map { it.lowercase() }.toSet(),
    )
}

/**
 * Brings mobs back to structures (woodland mansions, strongholds, ...) when a player walks in. Nothing runs for
 * structures nobody is in: each check only looks at the chunk every online player stands in (cached), mobs
 * spawn a few at a time near the players inside, are never saved with the chunk, and are removed again when
 * the structure has been empty for a while. A cleared structure rests for its cooldown (kept in structures.yml).
 */
class StructureFeature(private val plugin: FemMobsPlugin) {
    /** A generated structure in the world. [pieces] are its rooms and corridors. */
    class Site(val id: String, val world: UUID, val structure: NamespacedKey, val box: BoundingBox, val pieces: List<BoundingBox>) {
        fun contains(loc: Location): Boolean {
            if (!box.clone().expand(2.0).contains(loc.x, loc.y, loc.z)) return false
            return pieces.isEmpty() || pieces.any { it.clone().expand(3.0).contains(loc.x, loc.y, loc.z) }
        }
        val centerText: String get() = "X ${box.centerX.toInt()}, Z ${box.centerZ.toInt()}"
    }

    /** A structure that has mobs right now (or had, and keeps its progress for a while). All changes lock on it. */
    private class Active(val site: Site, val type: String) {
        /** Living mobs and how many each one stands for (more than 1 when stacked). */
        val units = HashMap<UUID, Int>()
        /** Mobs created for this visit that still count: alive or killed (despawned ones are taken off). */
        var spawned = 0
        var kills = 0
        @Volatile var lastSeen = System.currentTimeMillis()
        /** Players inside, with when they were last seen there. */
        val present = ConcurrentHashMap<UUID, Long>()
        val greeted: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        val alive: Int get() = units.values.sum()
    }

    private val mini = MiniMessage.miniMessage()
    private val file = File(plugin.dataFolder, "structures.yml")
    /** "world:chunkX:chunkZ" to the configured structures that touch that chunk. */
    private val chunkCache = ConcurrentHashMap<String, List<Site>>()
    private val sites = ConcurrentHashMap<String, Site>()
    private val active = ConcurrentHashMap<String, Active>()
    private val siteOf = ConcurrentHashMap<UUID, Active>()
    /** Site id to when its mobs may come back (epoch millis). */
    private val cooldowns = ConcurrentHashMap<String, Long>()
    /** Players told a structure was recently cleared, per site, so they hear it once per cooldown. */
    private val notified = ConcurrentHashMap<String, MutableSet<UUID>>()
    @Volatile private var task: ScheduledTask? = null
    /** "site|player" pairs already told that creative or spectator mode doesn't bring mobs. */
    private val creativeTold: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val settings: StructureSettings get() = plugin.structureSettings

    fun load() {
        cooldowns.clear()
        val now = System.currentTimeMillis()
        runCatching { YamlConfiguration.loadConfiguration(file).getStringList("cooldowns") }.getOrDefault(emptyList()).forEach { row ->
            val id = row.substringBeforeLast(';')
            val readyAt = row.substringAfterLast(';').toLongOrNull() ?: return@forEach
            if (readyAt > now) cooldowns[id] = readyAt
        }
    }

    private fun save() {
        val rows = cooldowns.entries.map { "${it.key};${it.value}" }
        Bukkit.getAsyncScheduler().runNow(plugin) {
            synchronized(file) { runCatching { YamlConfiguration().apply { set("cooldowns", rows) }.save(file) } }
        }
    }

    /** After the config (re)loads or a toggle: restart the check and drop structures whose type is now off. */
    fun applySettings() {
        task?.cancel()
        chunkCache.clear()
        val s = settings
        active.values.toList().forEach { run ->
            if (!s.enabled || s.types[run.type]?.enabled != true) forget(run)
        }
        val ticks = s.checkIntervalSeconds * 20L
        task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { tick() }, ticks, ticks)
    }

    fun shutdown() {
        task?.cancel()
        active.values.toList().forEach(::forget)
    }

    val activeCount: Int get() = active.size
    val aliveTotal: Int get() = active.values.sumOf { synchronized(it) { it.alive } }
    val restingCount: Int get() = cooldowns.count { it.value > System.currentTimeMillis() }

    fun tracks(entity: Entity) = siteOf.containsKey(entity.uniqueId)

    // ---------------------------------------------------------------- checking players

    private fun tick() {
        val s = settings
        if (!s.enabled) return
        val now = System.currentTimeMillis()
        // Structures nobody has been in for a while lose their mobs; long-forgotten ones are dropped.
        active.values.toList().forEach { run ->
            val idle = now - run.lastSeen
            if (idle > s.despawnAfterEmptySeconds * 1000L) despawn(run)
            if (idle > FORGET_AFTER_MS) {
                // Half cleared and then left: it still rests (half its cooldown), so stopping just short of the
                // clear and waiting doesn't skip the cooldown.
                val type = s.types[run.type]
                if (type != null && synchronized(run) { run.kills } * 2 >= type.killsToClear) {
                    cooldowns[run.site.id] = now + type.cooldownMinutes * 30_000
                    save()
                }
                forget(run)
            }
            leash(run)
        }
        if (cooldowns.entries.removeIf { it.value <= now }) save()
        notified.keys.removeIf { !cooldowns.containsKey(it) }
        if (creativeTold.size > 10_000) creativeTold.clear()
        // Spawning pauses while the server is struggling (getTPS isn't available on Folia).
        val lowTps = s.minTps > 0 && runCatching { Bukkit.getTPS()[0] < s.minTps }.getOrDefault(false)
        Bukkit.getOnlinePlayers().forEach { player -> player.scheduler.run(plugin, { visit(player, s, lowTps) }, null) }
    }

    /** Runs on the player's own thread. */
    private fun visit(player: Player, s: StructureSettings, lowTps: Boolean) {
        if (!player.isValid) return
        val loc = player.location
        if (s.worlds.isNotEmpty() && loc.world.name.lowercase() !in s.worlds) return
        val here = try { sitesAt(loc.world, loc.blockX shr 4, loc.blockZ shr 4) } catch (e: Exception) {
            plugin.logger.fine("Structure lookup failed near ${player.name}: ${e.message}"); return
        }
        val now = System.currentTimeMillis()
        val watching = player.gameMode == GameMode.SPECTATOR || player.gameMode == GameMode.CREATIVE
        for (site in here) {
            if (!site.contains(loc)) continue
            val type = s.byStructure[site.structure] ?: continue
            // Creative and spectator players don't bring mobs; say so once, so it doesn't look broken.
            if (watching) {
                if (creativeTold.add("${site.id}|${player.uniqueId}")) player.reply("structures.creative-mode",
                    "structure" to type.name, "mode" to player.gameMode.name.lowercase(), tone = Msg.Tone.MUTED)
                continue
            }
            val readyAt = cooldowns[site.id]
            if (readyAt != null && readyAt > now) { tellRecentlyCleared(player, site, type, readyAt); continue }
            if (readyAt != null && cooldowns.remove(site.id) != null) save()
            val run = active.computeIfAbsent(site.id) { Active(site, type.key) }
            run.lastSeen = now
            run.present[player.uniqueId] = now
            if (run.greeted.add(player.uniqueId)) send(player, plugin.chat.structures.activated, type, null)
            if (!lowTps) spawnSome(run, type, s, player, loc)
        }
    }

    /** The configured structures touching a chunk; looked up once per chunk, then cached. */
    private fun sitesAt(world: World, chunkX: Int, chunkZ: Int): List<Site> {
        val key = "${world.uid}:$chunkX:$chunkZ"
        chunkCache[key]?.let { return it }
        val wanted = settings.byStructure
        val found = if (wanted.isEmpty()) emptyList() else world.getStructures(chunkX, chunkZ).mapNotNull { generated ->
            @Suppress("DEPRECATION") val structureKey = generated.structure.key
            if (structureKey !in wanted) return@mapNotNull null
            val box = generated.boundingBox
            val id = "${world.name}|${structureKey.key}|${box.minX.toInt()}_${box.minY.toInt()}_${box.minZ.toInt()}"
            sites.computeIfAbsent(id) { Site(id, world.uid, structureKey, box, generated.pieces.map { it.boundingBox }) }
        }
        if (chunkCache.size > MAX_CACHED_CHUNKS) chunkCache.clear()
        chunkCache[key] = found
        return found
    }

    private fun tellRecentlyCleared(player: Player, site: Site, type: StructureType, readyAt: Long) {
        if (!notified.computeIfAbsent(site.id) { ConcurrentHashMap.newKeySet() }.add(player.uniqueId)) return
        send(player, plugin.chat.structures.recentlyCleared, type, (readyAt - System.currentTimeMillis()) / 1000)
    }

    private fun send(player: Player, template: String, type: StructureType, secondsLeft: Long?) {
        if (template.isBlank()) return
        val text = mini.deserialize(Msg.prefix + template,
            Placeholder.unparsed("structure", type.name),
            Placeholder.unparsed("time", EventFeature.humanTime(roundUpToMinute(secondsLeft ?: type.cooldownMinutes * 60))))
        player.scheduler.run(plugin, { player.sendMessage(text) }, null)
    }

    /** "23 minutes" reads better than "22 min 41 s" for a cooldown. */
    private fun roundUpToMinute(seconds: Long) = if (seconds < 60) seconds.coerceAtLeast(1) else ((seconds + 59) / 60) * 60

    // ---------------------------------------------------------------- spawning

    private fun spawnSome(run: Active, type: StructureType, s: StructureSettings, player: Player, loc: Location) {
        val now = System.currentTimeMillis()
        val players = run.present.values.count { now - it < s.checkIntervalSeconds * 2500L }.coerceAtLeast(1)
        val target = (type.maxAlive + type.extraPerPlayer * (players - 1)).coerceAtMost(type.mobsPerClear)
        val serverRoom = s.maxMobsTotal - aliveTotal
        val spawned = mutableListOf<LivingEntity>()
        synchronized(run) {
            val count = minOf(s.spawnPerCheck, target - run.alive, type.mobsPerClear - run.spawned, serverRoom)
            for (i in 0 until count) {
                val spot = findSpot(run.site, loc, s, type.inWater) ?: break
                spawn(run, type, type.pick(), spot)?.let(spawned::add)
            }
        }
        // Outside the lock: a merge can touch another structure's record too.
        spawned.forEach(plugin.stacker::mergeNew)
    }

    /** A floor inside one of the structure's rooms, some distance from the player, in a chunk this thread owns. */
    private fun findSpot(site: Site, near: Location, s: StructureSettings, inWater: Boolean): Location? {
        val world = near.world
        val reach = s.maxSpawnDistance
        val rooms = site.pieces.ifEmpty { listOf(site.box) }.filter { piece ->
            piece.maxX >= near.x - reach && piece.minX <= near.x + reach && piece.maxZ >= near.z - reach && piece.minZ <= near.z + reach &&
                piece.maxY >= near.y - 24 && piece.minY <= near.y + 24
        }
        if (rooms.isEmpty()) return null
        val random = ThreadLocalRandom.current()
        repeat(SPOT_ATTEMPTS) {
            val room = rooms[random.nextInt(rooms.size)]
            val x = floor(random.nextDouble(room.minX, room.maxX.coerceAtLeast(room.minX + 1))).toInt()
            val z = floor(random.nextDouble(room.minZ, room.maxZ.coerceAtLeast(room.minZ + 1))).toInt()
            val dx = x + 0.5 - near.x
            val dz = z + 0.5 - near.z
            val distance2 = dx * dx + dz * dz
            if (distance2 < s.minSpawnDistance * s.minSpawnDistance || distance2 > reach * reach) return@repeat
            if (!world.isChunkLoaded(x shr 4, z shr 4) || !Bukkit.isOwnedByCurrentRegion(world, x shr 4, z shr 4)) return@repeat
            if (plugin.noSpawnZones.blocking(world, x + 0.5, z + 0.5) != null) return@repeat
            val top = minOf(room.maxY.toInt(), near.blockY + 12)
            val bottom = maxOf(room.minY.toInt(), near.blockY - 16, world.minHeight + 1)
            val spot = if (inWater) {
                // Room for an elder guardian (2x2x2): the spot is the corner where the four columns meet.
                val y = (top downTo bottom).firstOrNull { isOpenWater(world, x, it, z) } ?: return@repeat
                Location(world, x + 1.0, y.toDouble(), z + 1.0, random.nextFloat() * 360f, 0f)
            } else {
                val y = (top downTo bottom).firstOrNull { canStandOn(world, x, it, z) } ?: return@repeat
                Location(world, x + 0.5, y + 1.0, z + 0.5, random.nextFloat() * 360f, 0f)
            }
            if (spot.getNearbyPlayers(s.minSpawnDistance * 0.75).isNotEmpty()) return@repeat
            return spot
        }
        return null
    }

    private fun canStandOn(world: World, x: Int, y: Int, z: Int): Boolean {
        val ground = world.getBlockAt(x, y, z)
        if (!ground.type.isSolid || ground.isLiquid || Tag.LEAVES.isTagged(ground.type)) return false
        return (1..2).all { dy ->
            val block = world.getBlockAt(x, y + dy, z)
            block.isPassable && !block.isLiquid && block.type != Material.FIRE && block.type != Material.LAVA
        }
    }

    private fun isOpenWater(world: World, x: Int, y: Int, z: Int): Boolean {
        for (dx in 0..1) for (dy in 0..1) for (dz in 0..1) {
            if (world.getBlockAt(x + dx, y + dy, z + dz).type != Material.WATER) return false
        }
        return true
    }

    /** Called with the run locked. */
    private fun spawn(run: Active, type: StructureType, mob: StructureMob, spot: Location): LivingEntity? {
        fun mark(entity: LivingEntity) {
            entity.addScoreboardTag(TAG)
            entity.addScoreboardTag(TYPE_TAG_PREFIX + type.key)
            // Never saved with the chunk, so nothing is left behind; FemMobs removes them when the structure empties.
            entity.isPersistent = false
            entity.removeWhenFarAway = false
            // Profiles glow for events; inside a structure that would show every mob through the walls.
            if (!settings.glowing) entity.isGlowing = false
            run.units[entity.uniqueId] = 1
            siteOf[entity.uniqueId] = run
        }
        try {
            val entity = if (mob.profile != null) plugin.spawnProfile(mob.profile, spot) { mark(it) }
            else {
                @Suppress("UNCHECKED_CAST")
                spot.world.spawn(spot, mob.type!!.entityClass as Class<LivingEntity>, true) { mark(it) }
            }
            if (!entity.isValid) {
                // A protection plugin blocked it: it never existed, so it mustn't count as alive (the structure
                // could never be cleared).
                run.units.remove(entity.uniqueId)
                siteOf.remove(entity.uniqueId)
                return null
            }
            run.spawned++
            return entity
        } catch (failure: Throwable) {
            plugin.logger.log(Level.WARNING, "Failed to spawn '${mob.key}' in a ${type.name}", failure)
            return null
        }
    }

    // ---------------------------------------------------------------- tracking (from the plugin's listeners)

    /** A structure mob died. [replacement] is the rest of its stack, which takes its place. */
    fun onDeath(entity: Entity, replacement: Pair<LivingEntity, Int>?) {
        val run = siteOf.remove(entity.uniqueId) ?: return
        var cleared = false
        synchronized(run) {
            run.units.remove(entity.uniqueId)
            run.kills++
            if (replacement != null) {
                run.units[replacement.first.uniqueId] = replacement.second
                siteOf[replacement.first.uniqueId] = run
            }
            val type = settings.types[run.type]
            if (type != null && run.kills >= type.killsToClear && active.remove(run.site.id, run)) cleared = true
        }
        if (cleared) cleared(run)
    }

    /** Despawned, unloaded, removed: it no longer counts, so another can take its place. */
    fun onGone(entity: Entity) {
        val run = siteOf.remove(entity.uniqueId) ?: return
        synchronized(run) { run.spawned -= run.units.remove(entity.uniqueId) ?: 0 }
    }

    /** The stacker moved [moved] mobs from one stack into another. */
    fun onMerged(from: UUID, into: UUID, moved: Int) {
        siteOf[from]?.let { run ->
            synchronized(run) {
                val left = (run.units[from] ?: 0) - moved
                if (left > 0) run.units[from] = left else { run.units.remove(from); siteOf.remove(from) }
                run.spawned -= moved
            }
        }
        siteOf[into]?.let { run -> synchronized(run) { run.units.merge(into, moved, Int::plus); run.spawned += moved } }
    }

    private fun cleared(run: Active) {
        val type = settings.types[run.type]
        val minutes = type?.cooldownMinutes ?: 45
        cooldowns[run.site.id] = System.currentTimeMillis() + minutes * 60_000
        // Mobs still around can be fought; they're no longer tracked and vanish when their chunk unloads.
        synchronized(run) { run.units.keys.forEach(siteOf::remove); run.units.clear() }
        save()
        if (type != null) run.present.keys.mapNotNull(Bukkit::getPlayer).forEach { player ->
            notified.computeIfAbsent(run.site.id) { ConcurrentHashMap.newKeySet() }.add(player.uniqueId)
            send(player, plugin.chat.structures.cleared, type, null)
        }
    }

    /** Removes the structure's mobs but keeps its progress, so the next visitor carries on from there. */
    private fun despawn(run: Active) {
        val ids = synchronized(run) {
            val ids = run.units.keys.toList()
            run.spawned -= run.alive
            run.units.clear()
            ids
        }
        run.present.clear()
        ids.forEach { id ->
            siteOf.remove(id)
            Bukkit.getEntity(id)?.let { entity -> entity.scheduler.run(plugin, { entity.remove() }, null) }
        }
    }

    /** Mobs that wandered or were led more than [LEASH] blocks out of their structure are removed (and come back later). */
    private fun leash(run: Active) {
        val ids = synchronized(run) { run.units.keys.toList() }
        val area = run.site.box.clone().expand(LEASH)
        ids.forEach { id ->
            val entity = Bukkit.getEntity(id) ?: return@forEach
            entity.scheduler.run(plugin, {
                val loc = entity.location
                // Removing it calls onGone, which gives its spot back to the structure's budget.
                if (entity.isValid && (loc.world.uid != run.site.world || !area.contains(loc.x, loc.y, loc.z))) entity.remove()
            }, null)
        }
    }

    private fun forget(run: Active) {
        despawn(run)
        active.remove(run.site.id, run)
    }

    // ---------------------------------------------------------------- commands

    private val typeSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        settings.types.keys.filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    fun command(): LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("structures")
        .executes { ctx -> status(ctx.source.sender); 1 }
        .then(Commands.literal("list").executes { ctx -> status(ctx.source.sender); 1 })
        .then(Commands.literal("toggle")
            .executes { ctx -> toggle(ctx.source.sender, null); 1 }
            .then(Commands.argument("type", StringArgumentType.word()).suggests(typeSuggestions)
                .executes { ctx -> toggle(ctx.source.sender, StringArgumentType.getString(ctx, "type")); 1 }))
        .then(Commands.literal("reset").executes { ctx -> reset(ctx.source.sender); 1 })
        .then(Commands.literal("check")
            .then(Commands.argument("x", IntegerArgumentType.integer()).then(Commands.argument("y", IntegerArgumentType.integer())
                .then(Commands.argument("z", IntegerArgumentType.integer()).executes { ctx ->
                    check(ctx.source.sender, IntegerArgumentType.getInteger(ctx, "x"), IntegerArgumentType.getInteger(ctx, "y"), IntegerArgumentType.getInteger(ctx, "z")); 1
                }))))

    fun toggle(sender: CommandSender, typeKey: String?) {
        val s = settings
        if (typeKey == null) {
            plugin.setConfigValue(sender, "structures.enabled", !s.enabled, Msg.text("admin.structures.turned", "state" to onOffText(!s.enabled)))
            return
        }
        val type = s.types[typeKey.lowercase()]
        if (type == null) { plugin.tellText(sender, "admin.structures.unknown-type", "type" to typeKey, "types" to s.types.keys.joinToString(", ")); return }
        plugin.setConfigValue(sender, "structures.types.${type.key}.enabled", !type.enabled, Msg.text("admin.structures.type-turned",
            "type" to type.name, "state" to onOffText(!type.enabled), "note" to if (!s.enabled) Texts.parse("admin.structures.still-off") else Component.empty()))
    }

    /** Where [loc] is: the configured structure it's inside, or null. */
    private fun siteAt(loc: Location): Site? =
        runCatching { sitesAt(loc.world, loc.blockX shr 4, loc.blockZ shr 4) }.getOrDefault(emptyList()).firstOrNull { it.contains(loc) }

    /** One line about a structure: resting, active, or ready. */
    private fun describe(site: Site): String {
        val s = settings
        val name = s.byStructure[site.structure]?.name ?: site.structure.key
        val readyAt = cooldowns[site.id]
        val run = active[site.id]
        val now = System.currentTimeMillis()
        return when {
            readyAt != null && readyAt > now -> t("admin.structures.site-resting", "structure" to name, "at" to site.centerText,
                "time" to EventFeature.humanTime(roundUpToMinute((readyAt - now) / 1000)))
            run != null -> synchronized(run) {
                val type = s.types[run.type]
                t("admin.structures.site-active", "structure" to name, "at" to site.centerText, "alive" to run.alive, "kills" to run.kills, "needed" to (type?.killsToClear ?: "?"))
            }
            else -> t("admin.structures.site-ready", "structure" to name, "at" to site.centerText, "seconds" to s.checkIntervalSeconds)
        }
    }

    private fun status(sender: CommandSender) {
        if (sender is Player) sender.scheduler.run(plugin, { sendStatus(sender, sender.location) }, null)
        else sendStatus(sender, null)
    }

    /** Runs on the player's thread when [here] is set, so the lines arrive in order. */
    private fun sendStatus(sender: CommandSender, here: Location?) {
        val s = settings
        sender.sendMessage(Msg.text("admin.structures.title", "state" to onOffText(s.enabled), tone = if (s.enabled) Msg.Tone.SUCCESS else Msg.Tone.MUTED))
        if (here != null && sender is Player) {
            val site = siteAt(here)
            sender.sendMessage(if (site == null) Msg.detailText("admin.structures.not-inside") else Msg.detailText("admin.structures.inside", "site" to describe(site)))
            if (site != null && (sender.gameMode == GameMode.CREATIVE || sender.gameMode == GameMode.SPECTATOR)) {
                sender.sendMessage(Msg.text("admin.structures.creative-mode", "mode" to sender.gameMode.name.lowercase(), tone = Msg.Tone.ERROR))
            }
        }
        sender.sendMessage(Msg.detailText("admin.structures.right-now", "active" to activeCount, "alive" to aliveTotal, "max" to s.maxMobsTotal, "resting" to restingCount))
        sender.sendMessage(Msg.detailText("admin.structures.types"))
        s.types.values.forEach { type ->
            sender.sendMessage(Msg.entry(type.name, t("admin.structures.type-details", "per-clear" to type.mobsPerClear, "at-once" to type.maxAlive, "minutes" to type.cooldownMinutes),
                "/structure toggle ${type.key}", run = true,
                hover = t("admin.structures.type-hover", "type" to type.name, "state" to onOffText(!type.enabled)),
                tag = t(if (type.enabled) "admin.tag-on" else "admin.tag-off"), tagColor = if (type.enabled) Msg.SUCCESS_COLOR else Msg.MUTED_COLOR))
        }
        sender.sendMessage(Msg.commandText("/structure toggle", "admin.structures.toggle"))
        sender.sendMessage(Msg.commandText("/structure reset", "admin.structures.reset"))
    }

    /**
     * The structure with respawns closest to [loc] within [RESET_RADIUS] blocks (0 when inside it), looking only at
     * loaded chunks this thread owns. Null when there is none.
     */
    private fun nearestSite(loc: Location): Pair<Site, Double>? {
        val world = loc.world
        val wanted = settings.byStructure
        val radiusChunks = RESET_RADIUS.toInt() shr 4
        val cx = loc.blockX shr 4
        val cz = loc.blockZ shr 4
        val found = HashMap<String, Site>()
        for (x in cx - radiusChunks..cx + radiusChunks) for (z in cz - radiusChunks..cz + radiusChunks) {
            if (!world.isChunkLoaded(x, z) || !Bukkit.isOwnedByCurrentRegion(world, x, z)) continue
            runCatching { sitesAt(world, x, z) }.getOrDefault(emptyList()).forEach { if (it.structure in wanted) found[it.id] = it }
        }
        return found.values.map { site ->
            if (site.contains(loc)) return site to 0.0
            // Distance to the nearest room (or the whole box), not to the center: big structures are reachable sooner.
            site to site.pieces.ifEmpty { listOf(site.box) }.minOf { piece ->
                val dx = maxOf(piece.minX - loc.x, 0.0, loc.x - piece.maxX)
                val dz = maxOf(piece.minZ - loc.z, 0.0, loc.z - piece.maxZ)
                kotlin.math.sqrt(dx * dx + dz * dz)
            }
        }.filter { it.second <= RESET_RADIUS }.minByOrNull { it.second }
    }

    private fun reset(sender: CommandSender) {
        if (sender !is Player) { sender.reply("admin.structures.reset-only-players"); return }
        sender.scheduler.run(plugin, {
            if (!settings.enabled) { sender.reply("admin.structures.reset-off"); return@run }
            val nearest = nearestSite(sender.location)
            if (nearest == null) { sender.reply("admin.structures.reset-none-near", "radius" to RESET_RADIUS.toInt()); return@run }
            val (site, distance) = nearest
            cooldowns.remove(site.id)
            notified.remove(site.id)
            creativeTold.removeIf { it.startsWith(site.id + "|") }
            // Dropping the visit also forgets who was greeted, so the "activated" message shows again on the way in.
            active[site.id]?.let(::forget)
            save()
            val name = settings.byStructure[site.structure]?.name ?: site.structure.key
            if (distance > 0) {
                sender.reply("admin.structures.reset-nearby", "structure" to name, "at" to site.centerText, "distance" to distance.toInt())
                return@run
            }
            if (sender.gameMode == GameMode.CREATIVE || sender.gameMode == GameMode.SPECTATOR) {
                sender.reply("admin.structures.reset-creative", "structure" to name, "mode" to sender.gameMode.name.lowercase())
                return@run
            }
            sender.reply("admin.structures.reset-here", "structure" to name)
            visit(sender, settings, lowTps = false)
        }, null)
    }

    /** Admin check of any spot: which structures are there and whether FemMobs sees the spot as inside one. */
    private fun check(requester: CommandSender, x: Int, y: Int, z: Int) {
        // The answer comes a moment later; RCON has hung up by then, so non-players get it in the server log.
        val sender: CommandSender = if (requester is Player) requester else Bukkit.getConsoleSender()
        val world = (sender as? Player)?.world ?: plugin.mainWorld()
        world.getChunkAtAsync(x shr 4, z shr 4).whenComplete { _, error ->
            if (error != null) { plugin.tellText(sender, "admin.structures.check-chunk-failed", "error" to error.message); return@whenComplete }
            Bukkit.getRegionScheduler().execute(plugin, world, x shr 4, z shr 4) {
                val all = runCatching { world.getStructures(x shr 4, z shr 4).toList() }.getOrElse {
                    plugin.tellText(sender, "admin.structures.check-failed", "error" to it.message); return@execute
                }
                val lines = mutableListOf(t("admin.structures.check-header", "x" to x, "y" to y, "z" to z, "world" to world.name, "count" to all.size))
                all.forEach { generated ->
                    @Suppress("DEPRECATION") val key = generated.structure.key
                    val type = settings.byStructure[key]
                    val box = generated.boundingBox
                    lines += t("admin.structures.check-structure", "key" to key, "type" to (type?.name ?: t("admin.structures.check-no-respawns")),
                        "box" to "X ${box.minX.toInt()}..${box.maxX.toInt()}, Y ${box.minY.toInt()}..${box.maxY.toInt()}, Z ${box.minZ.toInt()}..${box.maxZ.toInt()}",
                        "rooms" to generated.pieces.size)
                }
                val site = siteAt(Location(world, x + 0.5, y + 0.5, z + 0.5))
                lines += if (site == null) t("admin.structures.check-outside") else t("admin.structures.check-inside", "site" to describe(site))
                lines.forEach { line -> sender.sendMessage(Msg.detail(line)) }
            }
        }
    }

    companion object {
        /** On every structure mob; FemItems can match `femmobs.structure.<type>` for drops. */
        const val TAG = "femmobs.structure"
        const val TYPE_TAG_PREFIX = "femmobs.structure."
        private const val SPOT_ATTEMPTS = 16
        private const val MAX_CACHED_CHUNKS = 50_000
        private const val FORGET_AFTER_MS = 30 * 60_000L
        /** How far (blocks) outside its structure a structure mob may go before it's removed. */
        private val LEASH: Double get() = Tuning.current.structureLeash
        /** How far `/structure reset` looks for a structure when you're not inside one. */
        private val RESET_RADIUS: Double get() = Tuning.current.structureResetRange
    }
}
