package dev.femmobs

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.Bukkit
import org.bukkit.HeightMap
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.World
import org.bukkit.command.CommandSender
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityTransformEvent
import org.bukkit.event.entity.ItemMergeEvent
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class EventMode { FIXED, KEEP_POPULATION }

/** How hard an event is; shown as a colored label in the menu and the event list. */
enum class Difficulty(val label: String, val color: net.kyori.adventure.text.format.NamedTextColor) {
    EASY("Easy", net.kyori.adventure.text.format.NamedTextColor.GREEN),
    MEDIUM("Medium", net.kyori.adventure.text.format.NamedTextColor.GOLD),
    HARD("Hard", net.kyori.adventure.text.format.NamedTextColor.RED),
    BOSS("☠ Boss", net.kyori.adventure.text.format.NamedTextColor.DARK_RED),
}

/** A roster entry: either a relative [weight] for random picks, or an exact [amount]. */
class RosterEntry(val profile: MobProfile, val weight: Int, val amount: Int?)

/** Messages are MiniMessage text; see [EventSpec] placeholders in the config comments. */
class EventMessages(
    val start: String,
    val warning: String,
    val endTime: String,
    val endCleared: String,
    val endStopped: String,
    val leaderboard: String,
    val leaderboardEntry: String,
    val bossBar: String,
    val dropCleanup: String,
    val rewards: String,
    val rewardsSolo: String,
    /** Sent only to each rewarded player: what they got. <items>, plus the usual event placeholders. */
    val rewardsReceived: String,
    /** Sent to the players fighting an event when it grows for more players. */
    val scaled: String,
)

/** Console commands run for players who took part in a won event. `<player>` is replaced with their name. */
class EventRewards(
    /** Rewards are only given when at least this many players dealt damage to the event's mobs. */
    val minPlayers: Int,
    val everyone: List<String>,
    /** Extra commands for the player with the most kills. */
    val top: List<String>,
)

/** A server event template. Where it happens is chosen when it starts: around the player, with a radius. */
class EventSpec(
    val key: String,
    val name: String,
    val icon: Material,
    val mode: EventMode,
    val difficulty: Difficulty,
    /** Fixed: total mobs spawned. Keep population: how many stay alive at once. With exact amounts: their sum. */
    val mobs: Int,
    val respawnSeconds: Long,
    val durationSeconds: Long,
    val roster: List<RosterEntry>,
    val boss: MobProfile?,
    val warningsSeconds: List<Long>,
    val bossBarColor: BossBar.Color,
    val leaderboardSize: Int,
    val locationRounding: Int,
    /** Event mobs get the glowing outline so players can find them through walls and terrain. */
    val glowing: Boolean,
    /** Seconds after the event ends before regular mobs' unclaimed drops are removed (0 = never). */
    val dropCleanupSeconds: Int,
    val rewards: EventRewards?,
    val messages: EventMessages,
    /** false: this event never grows with more players (see `event-scaling`). */
    val scales: Boolean = true,
    /** Overrides `event-scaling.mobs-per-player` for this event (boss battles grow their escort less). */
    val mobsPerPlayer: Double? = null,
) {
    /** True when the roster lists exact amounts instead of weights. */
    val exact: Boolean get() = roster.first().amount != null

    fun rosterText(): String =
        if (exact) roster.joinToString(", ") { t("units.item", "amount" to it.amount, "item" to it.profile.name) }
        else roster.joinToString(", ") { "${it.profile.name} (${it.weight * 100 / roster.sumOf { r -> r.weight }}%)" }

    fun pickProfile(): MobProfile {
        var roll = ThreadLocalRandom.current().nextInt(roster.sumOf { it.weight })
        for (entry in roster) {
            roll -= entry.weight
            if (roll < 0) return entry.profile
        }
        return roster.last().profile
    }
}

fun loadEvent(
    key: String, section: ConfigurationSection, profiles: Map<String, MobProfile>, maxMobs: Int, defaults: EventMessages,
    warn: (String) -> Unit = {},
): EventSpec {
    val path = "events.$key"
    fun profile(name: String, at: String) = profiles[name] ?: throw MissingContent("Unknown mob profile '$name' at $at (no such id in mobs/)")
    val mode = when (val raw = section.getString("mode", "fixed")!!.lowercase().replace('_', '-')) {
        "fixed" -> EventMode.FIXED
        "keep-population" -> EventMode.KEEP_POPULATION
        else -> throw IllegalArgumentException("$path.mode must be 'fixed' or 'keep-population', not '$raw'")
    }
    val duration = section.getLong("duration-seconds", 600)
    require(duration in 10..86_400) { "$path.duration-seconds must be between 10 and 86400" }
    val rows = section.getMapList("roster")
    val roster = rows.mapIndexedNotNull { index, row ->
        val at = "$path.roster[$index]"
        val name = row["profile"]?.toString() ?: throw IllegalArgumentException("Missing profile at $at")
        require(!(row.containsKey("weight") && row.containsKey("amount"))) { "Use either weight or amount, not both, at $at" }
        val amount = if (row.containsKey("amount")) {
            row["amount"]?.toString()?.toIntOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("amount must be a number above 0 at $at")
        } else null
        val weight = row["weight"]?.toString()?.toIntOrNull() ?: 1
        require(weight > 0) { "weight must be above 0 at $at" }
        // A mob that isn't in mobs/ (removed, or a typo) is left out of the roster with a warning.
        val profile = profiles[name] ?: run { warn("$at: there's no mob profile '$name' in mobs/, left out"); return@mapIndexedNotNull null }
        RosterEntry(profile, weight, amount)
    }
    if (roster.isEmpty() && rows.isNotEmpty()) throw MissingContent("none of the mobs in $path.roster are in mobs/")
    require(roster.isNotEmpty()) { "$path.roster needs at least one profile" }
    require(roster.all { it.amount != null } || roster.none { it.amount != null }) {
        "$path.roster must use amount on every entry (exact numbers) or on none (random by weight)"
    }
    // With exact amounts the total is their sum and `mobs` is ignored.
    val mobs = if (roster.first().amount != null) roster.sumOf { it.amount!! } else section.getInt("mobs", 20)
    require(mobs in 1..maxMobs) { "$path spawns $mobs mobs; it must be between 1 and max-mobs-per-wave ($maxMobs)" }
    val icon = section.getString("icon")?.let { name ->
        Material.matchMaterial(name)?.takeIf { it.isItem && !it.isAir } ?: throw IllegalArgumentException("Unknown or non-item icon '$name' in $path.icon")
    } ?: Material.IRON_SWORD
    val color = section.getString("boss-bar-color", "red")!!.uppercase().let { name ->
        runCatching { BossBar.Color.valueOf(name) }.getOrElse { throw IllegalArgumentException("Unknown boss-bar-color '$name' in $path") }
    }
    // No boss: leave the line out, or write `boss: none`.
    val boss = section.getString("boss")?.takeIf { it.isNotBlank() && !it.equals("none", ignoreCase = true) }?.let { profile(it, "$path.boss") }
    val msg = section.getConfigurationSection("messages")
    fun message(key: String, default: String) = msg?.getString(key) ?: default
    return EventSpec(
        key = key,
        name = section.getString("name", key)!!,
        icon = icon,
        mode = mode,
        difficulty = section.getString("difficulty")?.let { name ->
            runCatching { Difficulty.valueOf(name.uppercase()) }.getOrElse {
                throw IllegalArgumentException("$path.difficulty must be easy, medium, hard or boss, not '$name'")
            }
        } ?: if (boss?.boss?.abilities?.isNotEmpty() == true) Difficulty.BOSS else Difficulty.MEDIUM,
        mobs = mobs,
        respawnSeconds = section.getLong("respawn-seconds", 5).coerceIn(1, 3600),
        durationSeconds = duration,
        roster = roster,
        boss = boss,
        warningsSeconds = section.getLongList("warnings-seconds").filter { it in 1 until duration }.sortedDescending(),
        bossBarColor = color,
        leaderboardSize = section.getInt("leaderboard-size", 3).coerceIn(0, 10),
        locationRounding = section.getInt("location-rounding", 50).coerceIn(1, 1000),
        glowing = section.getBoolean("glowing", true),
        dropCleanupSeconds = section.getInt("drop-cleanup-seconds", 60).coerceIn(0, 3600),
        rewards = section.getConfigurationSection("rewards")?.let { rewards ->
            EventRewards(
                minPlayers = rewards.getInt("min-players", 2).coerceAtLeast(1),
                everyone = rewards.getStringList("everyone").map { it.removePrefix("/") },
                top = rewards.getStringList("top").map { it.removePrefix("/") },
            )
        }?.takeIf { it.everyone.isNotEmpty() || it.top.isNotEmpty() },
        scales = section.getBoolean("scaling", true),
        mobsPerPlayer = if (section.contains("mobs-per-player")) section.getDouble("mobs-per-player").coerceIn(0.0, 5.0) else null,
        messages = EventMessages(
            start = message("start", defaults.start),
            warning = message("warning", defaults.warning),
            endTime = message("end-time", defaults.endTime),
            endCleared = message("end-cleared", defaults.endCleared),
            endStopped = message("end-stopped", defaults.endStopped),
            leaderboard = message("leaderboard", defaults.leaderboard),
            leaderboardEntry = message("leaderboard-entry", defaults.leaderboardEntry),
            bossBar = message("boss-bar", defaults.bossBar),
            dropCleanup = message("drop-cleanup", defaults.dropCleanup),
            rewards = message("rewards", defaults.rewards),
            rewardsSolo = message("rewards-solo", defaults.rewardsSolo),
            rewardsReceived = message("rewards-received", defaults.rewardsReceived),
            scaled = message("scaled", defaults.scaled),
        ),
    )
}

/** An X/Z box (full height) where event mobs never spawn, e.g. the spawn region. */
class NoSpawnZone(val name: String, val world: String, val minX: Int, val minZ: Int, val maxX: Int, val maxZ: Int)

class NoSpawnZones(val buffer: Int, val zones: List<NoSpawnZone>) {
    /** The zone (grown by [buffer] plus [extra] blocks) that contains this column, or null. */
    fun blocking(world: World, x: Double, z: Double, extra: Double = 0.0): NoSpawnZone? = zones.firstOrNull { zone ->
        val grow = buffer + extra
        zone.world == world.name && x >= zone.minX - grow && x <= zone.maxX + 1 + grow && z >= zone.minZ - grow && z <= zone.maxZ + 1 + grow
    }

    /** True when every point within [radius] of the center is inside a zone (plus buffer). */
    fun coversCircle(world: World, x: Double, z: Double, radius: Double): Boolean = zones.any { zone ->
        zone.world == world.name &&
            x - radius >= zone.minX - buffer && x + radius <= zone.maxX + 1 + buffer &&
            z - radius >= zone.minZ - buffer && z + radius <= zone.maxZ + 1 + buffer
    }
}

fun loadNoSpawnZones(section: ConfigurationSection?, defaultWorld: String = "world"): NoSpawnZones {
    val zones = section?.getConfigurationSection("zones")?.getKeys(false)?.map { key ->
        val at = "no-spawn-zones.zones.$key"
        val zone = section.getConfigurationSection("zones.$key") ?: throw IllegalArgumentException("$at must be a section")
        fun coord(name: String) = if (zone.contains(name)) zone.getInt(name) else throw IllegalArgumentException("$at.$name is missing")
        val (x1, x2) = coord("min-x") to coord("max-x")
        val (z1, z2) = coord("min-z") to coord("max-z")
        NoSpawnZone(key, zone.getString("world")?.takeIf { it.isNotBlank() } ?: defaultWorld, minOf(x1, x2), minOf(z1, z2), maxOf(x1, x2), maxOf(z1, z2))
    } ?: emptyList()
    return NoSpawnZones((section?.getInt("buffer", 16) ?: 16).coerceIn(0, 500), zones)
}

/**
 * Events grow with the number of players fighting them, so groups still get a fight. Each player after the first
 * gives bosses [bossHealthPerPlayer] more effective health (they take less damage; vanilla caps max health) and
 * adds [mobsPerPlayer] more mobs, up to the caps. It never shrinks when players leave.
 */
class ScalingSpec(
    val enabled: Boolean,
    val startAfterSeconds: Int,
    val bossHealthPerPlayer: Double,
    val maxBossHealth: Double,
    val mobsPerPlayer: Double,
    val maxMobs: Double,
) {
    fun bossMultiplier(players: Int) = if (!enabled) 1.0 else min(1 + bossHealthPerPlayer * (players - 1).coerceAtLeast(0), maxBossHealth)
    fun mobMultiplier(players: Int, perPlayer: Double? = null) =
        if (!enabled) 1.0 else min(1 + (perPlayer ?: mobsPerPlayer) * (players - 1).coerceAtLeast(0), maxMobs)
}

fun loadScaling(section: ConfigurationSection?) = ScalingSpec(
    enabled = section?.getBoolean("enabled", true) ?: true,
    startAfterSeconds = (section?.getInt("start-after-seconds", 20) ?: 20).coerceIn(0, 600),
    bossHealthPerPlayer = (section?.getDouble("boss-health-per-player", 0.4) ?: 0.4).coerceIn(0.0, 5.0),
    maxBossHealth = (section?.getDouble("max-boss-health", 3.0) ?: 3.0).coerceIn(1.0, 20.0),
    mobsPerPlayer = (section?.getDouble("mobs-per-player", 0.35) ?: 0.35).coerceIn(0.0, 5.0),
    maxMobs = (section?.getDouble("max-mobs", 2.5) ?: 2.5).coerceIn(1.0, 10.0),
)

/** Automatic events: a weighted random event at a random spot a set distance from a center (usually 0 0). */
class ScheduleSpec(
    val enabled: Boolean,
    val everyMinutes: Long,
    val randomMinutes: Long,
    val minPlayers: Int,
    val world: String,
    val centerX: Double,
    val centerZ: Double,
    val minDistance: Int,
    val maxDistance: Int,
    val radius: Int,
    /** Event key to relative chance. */
    val weights: Map<String, Int>,
    /** Scheduled boss arenas (instances), rolled against [weights]; null when off. */
    val bossArenas: BossArenaSpec? = null,
    /** Marked places for scheduled events; empty = a random spot around the center (the open-world way). */
    val areas: List<EventArea> = emptyList(),
)

/**
 * A marked place where scheduled events happen (`event-schedule.areas`): around [x]/[z] in [world], up to [spread]
 * blocks off, on the ground at or just below [y] when it's set (floating islands), else on the highest block. Picked
 * by relative [chance] among the areas that take the rolled event ([events] empty = every event).
 */
class EventArea(val key: String, val world: String, val x: Int, val y: Int?, val z: Int, val spread: Int, val chance: Int, val events: Set<String>)

/**
 * The schedule's boss arenas: with relative [chance] (next to the event chances) a boss arena instance opens for
 * the whole server instead of an event: one of [arenas] (instance type -> relative chance) at [difficulty], with a
 * [Join] window of [joinSeconds].
 */
class BossArenaSpec(val chance: Int, val difficulty: String, val joinSeconds: Int, val arenas: Map<String, Int>)

/** The schedule's roll for boss arenas, next to the event keys. */
const val BOSS_ARENA_ROLL = "<boss arena>"

fun loadSchedule(section: ConfigurationSection?, events: Map<String, EventSpec>, maxRadius: Int, warn: (String) -> Unit = {},
                 defaultWorld: String = "world"): ScheduleSpec {
    val path = "event-schedule"
    val weights = LinkedHashMap<String, Int>()
    section?.getConfigurationSection("events")?.getKeys(false)?.forEach { key ->
        if (key.lowercase() !in events) { warn("$path.events.$key: there's no event '$key' in events/, left out"); return@forEach }
        val weight = section.getInt("events.$key")
        require(weight >= 0) { "$path.events.$key must be 0 or more" }
        if (weight > 0) weights[key.lowercase()] = weight
    }
    val minDistance = section?.getInt("min-distance", 200) ?: 200
    val maxDistance = section?.getInt("max-distance", 500) ?: 500
    require(minDistance in 0..30_000_000 && maxDistance >= minDistance) { "$path: max-distance must be at least min-distance" }
    val radius = section?.getInt("radius", 30) ?: 30
    require(radius in EventFeature.MIN_RADIUS..maxRadius) { "$path.radius must be between ${EventFeature.MIN_RADIUS} and max-event-radius ($maxRadius)" }
    var enabled = section?.getBoolean("enabled", false) ?: false
    // Instance types are checked when one is rolled (instances.yml loads on its own).
    val arenaSection = section?.getConfigurationSection("boss-arenas")
    val bossArenas = arenaSection?.takeIf { it.getBoolean("enabled", false) }?.let { a ->
        val arenas = LinkedHashMap<String, Int>()
        a.getConfigurationSection("arenas")?.getKeys(false)?.forEach { key ->
            val weight = a.getInt("arenas.$key")
            require(weight >= 0) { "$path.boss-arenas.arenas.$key must be 0 or more" }
            if (weight > 0) arenas[key.lowercase()] = weight
        }
        val chance = a.getInt("chance", 35)
        require(chance >= 0) { "$path.boss-arenas.chance must be 0 or more" }
        if (chance == 0 || arenas.isEmpty()) null
        else BossArenaSpec(chance, a.getString("difficulty", "normal")!!.lowercase(), a.getInt("join-seconds", 120).coerceIn(10, 900), arenas)
    }
    val world = section?.getString("world")?.takeIf { it.isNotBlank() } ?: defaultWorld
    val areas = section?.getConfigurationSection("areas")?.getKeys(false)?.mapNotNull { key ->
        val at = "$path.areas.$key"
        val area = section.getConfigurationSection("areas.$key") ?: throw IllegalArgumentException("$at must be a section")
        fun coord(name: String) = if (area.contains(name)) area.getInt(name) else throw IllegalArgumentException("$at.$name is missing")
        val chance = area.getInt("chance", 1)
        require(chance >= 0) { "$at.chance must be 0 or more" }
        val listed = area.getStringList("events").map { it.lowercase() }
        val known = listed.filter { it in events }
        (listed - known.toSet()).forEach { warn("$at.events: there's no event '$it' in events/, left out") }
        if (chance == 0) return@mapNotNull null
        if (listed.isNotEmpty() && known.isEmpty()) { warn("$at takes none of the events that exist; it's left out"); return@mapNotNull null }
        EventArea(key, area.getString("world")?.takeIf { it.isNotBlank() } ?: world, coord("x"), if (area.contains("y")) area.getInt("y") else null,
            coord("z"), area.getInt("spread", 0).coerceIn(0, 1000), chance, known.toSet())
    } ?: emptyList()
    if (areas.isNotEmpty()) {
        // An event no area takes can't be scheduled.
        weights.keys.filter { key -> areas.none { it.events.isEmpty() || key in it.events } }.forEach { key ->
            warn("$path.events.$key: no area in $path.areas takes it, so it isn't scheduled"); weights.remove(key)
        }
    }
    if (enabled && weights.isEmpty() && bossArenas == null) {
        warn("$path is on, but none of its events (or boss arenas) can be scheduled; it stays off until one has a chance above 0")
        enabled = false
    }
    return ScheduleSpec(
        enabled = enabled,
        everyMinutes = (section?.getLong("every-minutes", 180) ?: 180).coerceIn(5, 10_080),
        randomMinutes = (section?.getLong("random-minutes", 30) ?: 30).coerceIn(0, 1_440),
        minPlayers = (section?.getInt("min-players", 3) ?: 3).coerceAtLeast(0),
        world = world,
        centerX = section?.getDouble("center-x", 0.0) ?: 0.0,
        centerZ = section?.getDouble("center-z", 0.0) ?: 0.0,
        minDistance = minDistance,
        maxDistance = maxDistance,
        radius = radius,
        weights = weights,
        bossArenas = bossArenas,
        areas = areas,
    )
}

/**
 * Runs server events: mobs spawn on the ground in a circle around where an admin stood, the server is told
 * roughly where, a boss bar shows progress to players nearby, and leftover mobs are removed when time runs out.
 */
class EventFeature(private val plugin: FemMobsPlugin) {
    private enum class EndReason { TIME, CLEARED, STOPPED, FAILED }

    private inner class ActiveEvent(
        val spec: EventSpec, val world: World,
        val centerX: Double, val centerY: Double, val centerZ: Double,
        val radius: Int, val locationText: String, val starter: UUID?,
    ) {
        /** The event's `boss:` mob(s); their drops are never cleaned up. */
        val bossIds: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        /** Item entities dropped by this event's regular mobs, removed a while after the event ends. */
        val droppedItems: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        /** Players who dealt damage to this event's mobs, with their latest names. */
        val participants = ConcurrentHashMap<UUID, String>()
        val tag = EVENT_TAG_PREFIX + UUID.randomUUID().toString().replace("-", "")
        val alive: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        val pending = AtomicInteger(0)
        val spawned = AtomicInteger(0)
        /** Profile key of each living mob, and spawns in flight per profile (for exact amounts). */
        val profileOf = ConcurrentHashMap<UUID, String>()
        val pendingByProfile = ConcurrentHashMap<String, AtomicInteger>()

        fun countOf(profile: MobProfile): Int =
            profileOf.values.count { it == profile.key } + (pendingByProfile[profile.key]?.get() ?: 0)
        val kills = ConcurrentHashMap<UUID, AtomicInteger>()
        val killerNames = ConcurrentHashMap<UUID, String>()
        val viewers: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        /** Players near the event in survival or adventure: who it scales for. */
        val fighters: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        @Volatile var scaledFor = 1
        @Volatile var bossHealth = 1.0
        @Volatile var mobScale = 1.0
        /** Extra mobs already added for more players (fixed mode). */
        var scaledExtra = 0
        val startedAt = System.currentTimeMillis()
        val warned: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        val endsAt = System.currentTimeMillis() + spec.durationSeconds * 1000
        val bar: BossBar = BossBar.bossBar(Component.text(spec.name), 1f, spec.bossBarColor, BossBar.Overlay.PROGRESS)
        @Volatile var active = true
        @Volatile var task: ScheduledTask? = null
        @Volatile var secondsSinceRespawn = 0L

        // Rounded up, so a fresh 15-minute event says "15 minutes", not "14 min 59 s".
        val secondsLeft: Long get() = ((endsAt - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0)

        /** Mobs still to deal with: alive plus any still spawning. */
        val remainingMobs: Int get() = alive.size + pending.get()

        fun resolver(vararg extra: TagResolver) = TagResolver.resolver(
            Placeholder.unparsed("event", spec.name),
            Placeholder.unparsed("location", locationText),
            Placeholder.unparsed("time", humanTime(secondsLeft)),
            Placeholder.unparsed("mobs", remainingMobs.toString()),
            Placeholder.unparsed("radius", radius.toString()),
            Placeholder.component("difficulty", mini.deserialize(plugin.chat.label(spec.difficulty))),
            *extra,
        )
    }

    private val active = ConcurrentHashMap<String, ActiveEvent>()
    private val mini = MiniMessage.miniMessage()
    private val scheduleFile = File(plugin.dataFolder, "schedule.yml")
    @Volatile private var scheduleTask: ScheduledTask? = null
    /** When the next automatic event is due (epoch millis); kept in schedule.yml across restarts. */
    @Volatile private var nextScheduledAt = 0L
    /** The last roll was a boss arena that couldn't open: the next roll (right after) is events only. */
    @Volatile private var arenaFailed = false

    val running: Collection<String> get() = active.values.map { "${it.spec.name}: ${humanTime(it.secondsLeft)} left, ${it.remainingMobs} mobs" }

    fun isRunning(key: String) = active.containsKey(key)

    /** "7:32 left · 18 mobs" for a running event, or null. */
    fun statusOf(key: String): String? = active[key]?.let { "${clockTime(it.secondsLeft)} left · ${it.remainingMobs} mobs" }

    // ---------------------------------------------------------------- commands

    private val eventSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        plugin.eventSpecs.keys.filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    /** Running events, scheduled boss arenas, and "all": what /event stop can take. */
    private val stopSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        (listOf("all") + active.keys + plugin.instances.scheduledKeys() + (if (plugin.instances.scheduledRunning()) listOf("arena") else emptyList()))
            .distinct().filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    /** Events and the schedule's boss arenas, for /event schedule now. */
    private val scheduleSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        (plugin.schedule.weights.keys + (plugin.schedule.bossArenas?.arenas?.keys ?: emptySet()))
            .filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    fun command(): LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("event")
        .executes { ctx -> help(ctx.source.sender); 1 }
        .then(Commands.literal("help").executes { ctx -> help(ctx.source.sender); 1 })
        .then(Commands.literal("list").executes { ctx -> list(ctx.source.sender); 1 })
        .then(Commands.literal("start").then(Commands.argument("event", StringArgumentType.word()).suggests(eventSuggestions)
            .executes { ctx -> startCommand(ctx.source.sender, StringArgumentType.getString(ctx, "event"), null) }
            .then(Commands.argument("radius", IntegerArgumentType.integer(MIN_RADIUS, 1000)).executes { ctx ->
                startCommand(ctx.source.sender, StringArgumentType.getString(ctx, "event"), IntegerArgumentType.getInteger(ctx, "radius"))
            })))
        .then(Commands.literal("schedule")
            .executes { ctx -> scheduleInfo(ctx.source.sender); 1 }
            .then(Commands.literal("now")
                .executes { ctx ->
                    ctx.source.sender.reply("admin.events.schedule-now")
                    launchScheduled(ctx.source.sender, 0)
                    1
                }
                .then(Commands.argument("what", StringArgumentType.word()).suggests(scheduleSuggestions).executes { ctx ->
                    forceScheduled(ctx.source.sender, StringArgumentType.getString(ctx, "what").lowercase()); 1
                })))
        .then(Commands.literal("stop")
            .executes { ctx -> stop(ctx.source.sender, null); 1 }
            .then(Commands.argument("event", StringArgumentType.word()).suggests(stopSuggestions)
                .executes { ctx -> stop(ctx.source.sender, StringArgumentType.getString(ctx, "event")); 1 }))

    private fun help(sender: CommandSender) {
        sender.sendMessage(Msg.text("admin.events.title", tone = Msg.Tone.INFO))
        sender.sendMessage(Msg.command("/event list", Texts.parse("admin.events.help-list"), fill = "/event list"))
        sender.sendMessage(Msg.command("/event start <event> [radius]", Texts.parse("admin.events.help-start", "radius" to DEFAULT_RADIUS)))
        sender.sendMessage(Msg.command("/event stop [event|arena|all]", Texts.parse("admin.events.help-stop"), fill = "/event stop "))
        sender.sendMessage(Msg.command("/event schedule", Texts.parse("admin.events.help-schedule"), fill = "/event schedule"))
        sender.sendMessage(Msg.command("/event schedule now [event|arena]", Texts.parse("admin.events.help-schedule-now"), fill = "/event schedule now "))
    }

    private fun startCommand(sender: CommandSender, eventKey: String, radius: Int?): Int {
        if (sender !is Player) { sender.reply("admin.events.only-players", "command" to "/event schedule now <event>"); return 0 }
        start(sender, eventKey, radius ?: DEFAULT_RADIUS.coerceAtMost(plugin.maxEventRadius))
        return 1
    }

    private fun list(sender: CommandSender) {
        val specs = plugin.eventSpecs
        if (specs.isEmpty()) { sender.reply("admin.events.none"); return }
        sender.sendMessage(Msg.text("admin.events.list-title", "count" to specs.size, tone = Msg.Tone.INFO))
        specs.values.sortedBy { it.difficulty.ordinal }.forEach { spec ->
            val run = active[spec.key]
            val state = if (run == null) t("admin.events.idle") else t("admin.events.running", "time" to humanTime(run.secondsLeft), "mobs" to run.remainingMobs)
            sender.sendMessage(Msg.entry(spec.key, "${spec.name} · ${describe(spec)} · $state",
                "/event start ${spec.key} 25", hover = t("admin.click-to-fill", "command" to "/event start ${spec.key} 25"),
                tag = spec.difficulty.label, tagColor = spec.difficulty.color))
        }
        val arenas = plugin.instances.scheduledStatus()
        if (arenas.isNotEmpty()) {
            sender.sendMessage(Msg.text("admin.events.arenas-title", tone = Msg.Tone.INFO))
            arenas.forEach { sender.sendMessage(Msg.detail(it)) }
            sender.sendMessage(Msg.command("/event stop arena", Texts.parse("admin.events.help-stop-arena"), fill = "/event stop arena"))
        }
    }

    fun describe(spec: EventSpec): String = when (spec.mode) {
        EventMode.FIXED -> t("admin.events.describe-fixed", "mobs" to spec.mobs)
        EventMode.KEEP_POPULATION -> t("admin.events.describe-keep", "mobs" to spec.mobs)
    } + (if (spec.exact) t("admin.events.describe-exact") else "") + (spec.boss?.let { " + ${it.name}" } ?: "") + ", ${humanTime(spec.durationSeconds)}"

    /** Starts [eventKey] centered on the player. Safe to call from any thread. */
    fun start(player: Player, eventKey: String, radius: Int) {
        val spec = plugin.eventSpecs[eventKey.lowercase()] ?: plugin.eventSpecs.values.firstOrNull { it.key.equals(eventKey, true) }
        if (spec == null) { plugin.tellText(player, "admin.events.unknown", "event" to eventKey, "events" to plugin.eventSpecs.keys.joinToString(", ")); return }
        val maxRadius = plugin.maxEventRadius
        if (radius !in MIN_RADIUS..maxRadius) { plugin.tellText(player, "admin.events.bad-radius", "min" to MIN_RADIUS, "max" to maxRadius); return }
        player.scheduler.run(plugin, {
            val center = player.location
            val zones = plugin.noSpawnZones
            if (zones.coversCircle(center.world, center.x, center.z, radius.toDouble())) {
                val zone = zones.blocking(center.world, center.x, center.z)
                plugin.tellText(player, "admin.events.inside-zone", "event" to spec.name, "zone" to zone?.name, "buffer" to zones.buffer)
                return@run
            }
            zones.blocking(center.world, center.x, center.z)?.let { zone ->
                plugin.tellText(player, "admin.events.partly-in-zone", "zone" to zone.name)
            }
            val biome = runCatching { center.block.biome.key.key.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) } }.getOrDefault("")
            val step = spec.locationRounding
            val roundedX = (center.x / step).roundToInt() * step
            val roundedZ = (center.z / step).roundToInt() * step
            val locationText = placeText(roundedX, roundedZ, biome)
            Bukkit.getGlobalRegionScheduler().execute(plugin) {
                if (launch(spec, center, radius, locationText, player.uniqueId)) {
                    plugin.tellText(player, "admin.events.started", "event" to spec.name, "radius" to radius)
                } else {
                    plugin.tellText(player, "admin.events.already-running", "event" to spec.name, "command" to "/event stop ${spec.key}")
                }
            }
        }, null)
    }

    /** Starts an event at [center]. Runs on the global region. Returns false if that event is already running. */
    private fun launch(spec: EventSpec, center: Location, radius: Int, locationText: String, starter: UUID?): Boolean {
        if (active.containsKey(spec.key)) return false
        val event = ActiveEvent(spec, center.world, center.x, center.y, center.z, radius, locationText, starter)
        active[spec.key] = event
        plugin.fights.begin(event.tag, spec.key, spec.name, spec.difficulty.name.lowercase(), event.world, event.centerX, event.centerZ, radius)
        broadcast(mini.deserialize(ChatMessages.labeled(spec.messages.start), event.resolver()))
        if (spec.exact) spec.roster.forEach { entry -> repeat(entry.amount!!) { queueSpawn(event, entry.profile) } }
        else repeat(spec.mobs) { queueSpawn(event, spec.pickProfile()) }
        spec.boss?.let { queueSpawn(event, it, boss = true) }
        event.task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { tick(event) }, 20L, 20L)
        return true
    }

    // ---------------------------------------------------------------- automatic schedule

    /** (Re)starts the schedule check after the config loads. */
    fun applySchedule() {
        scheduleTask?.cancel()
        val schedule = plugin.schedule
        val saved = runCatching { YamlConfiguration.loadConfiguration(scheduleFile).getLong("next-at", 0) }.getOrDefault(0)
        val now = System.currentTimeMillis()
        val longest = (schedule.everyMinutes + schedule.randomMinutes) * 60_000
        nextScheduledAt = if (saved in (now + 1)..(now + longest)) saved else nextTime(schedule)
        saveNextTime()
        scheduleTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { checkSchedule() }, 20L * 30, 20L * 30)
    }

    private fun nextTime(schedule: ScheduleSpec): Long {
        val jitter = if (schedule.randomMinutes > 0) ThreadLocalRandom.current().nextLong(-schedule.randomMinutes, schedule.randomMinutes + 1) else 0
        return System.currentTimeMillis() + (schedule.everyMinutes + jitter).coerceAtLeast(5) * 60_000
    }

    private fun saveNextTime() {
        runCatching { YamlConfiguration().apply { set("next-at", nextScheduledAt) }.save(scheduleFile) }
    }

    private fun checkSchedule() {
        val schedule = plugin.schedule
        if (!schedule.enabled || System.currentTimeMillis() < nextScheduledAt) return
        if (Bukkit.getOnlinePlayers().size < schedule.minPlayers || active.isNotEmpty() || plugin.instances.scheduledRunning()) {
            // Not now: too few players, or something is already running. Look again in 5 minutes.
            nextScheduledAt = System.currentTimeMillis() + 5 * 60_000
            saveNextTime()
            return
        }
        nextScheduledAt = nextTime(schedule)
        saveNextTime()
        launchScheduled(null, 0)
    }

    private fun scheduleInfo(sender: CommandSender) {
        val schedule = plugin.schedule
        val total = (schedule.weights.values.sum() + (schedule.bossArenas?.chance ?: 0)).coerceAtLeast(1)
        val minutes = ((nextScheduledAt - System.currentTimeMillis()) / 60_000).coerceAtLeast(0)
        sender.sendMessage(Msg.text("admin.events.schedule-title", "state" to Texts.parse(if (schedule.enabled) "admin.events.schedule-enabled" else "admin.events.schedule-disabled"),
            tone = if (schedule.enabled) Msg.Tone.SUCCESS else Msg.Tone.MUTED))
        sender.sendMessage(Msg.detailText("admin.events.schedule-timing", "every" to schedule.everyMinutes, "random" to schedule.randomMinutes, "next" to minutes, "players" to schedule.minPlayers))
        if (schedule.areas.isEmpty()) sender.sendMessage(Msg.detailText("admin.events.schedule-where", "min" to schedule.minDistance, "max" to schedule.maxDistance,
            "x" to schedule.centerX.roundToInt(), "z" to schedule.centerZ.roundToInt(), "world" to schedule.world, "radius" to schedule.radius))
        else sender.sendMessage(Msg.detailText("admin.events.schedule-areas-list", "radius" to schedule.radius, "areas" to schedule.areas.joinToString(", ") { a ->
            "${a.key} (${a.world} ${a.x} ${a.z}${if (a.events.isEmpty()) "" else ": " + a.events.joinToString("/")})" }))
        sender.sendMessage(Msg.detailText("admin.events.schedule-chances",
            "chances" to schedule.weights.entries.joinToString(", ") { (key, weight) -> "${plugin.eventSpecs[key]?.name ?: key} ${percent(weight, total)}" }))
        schedule.bossArenas?.let { a ->
            val arenaTotal = a.arenas.values.sum().coerceAtLeast(1)
            sender.sendMessage(Msg.detailText("admin.events.schedule-arenas", "chance" to percent(a.chance, total), "difficulty" to a.difficulty, "seconds" to a.joinSeconds,
                "arenas" to a.arenas.entries.joinToString(", ") { (key, weight) -> "$key ${percent(weight, arenaTotal)}" }))
        }
        sender.sendMessage(Msg.command("/event schedule now", Texts.parse("admin.events.help-schedule-now-short"), fill = "/event schedule now"))
    }

    /** Picks a weighted random event and open ground at a random spot, then starts it with exact coordinates. */
    private fun launchScheduled(requester: CommandSender?, attempt: Int, forced: String? = null) {
        val schedule = plugin.schedule
        // With areas, each area names its own world (checked once the event is rolled).
        val useAreas = schedule.areas.isNotEmpty()
        val world = if (useAreas) null else Bukkit.getWorld(schedule.world)
        val weights = LinkedHashMap(schedule.weights.filterKeys { it in plugin.eventSpecs })
        // Boss arenas are one more entry in the roll (only the first try: a retry is about finding ground).
        val arenas = schedule.bossArenas?.takeIf { attempt == 0 && !arenaFailed && forced == null }
        arenas?.let { weights[BOSS_ARENA_ROLL] = it.chance }
        arenaFailed = false
        if ((forced == null && weights.isEmpty()) || (!useAreas && world == null && (forced != null || weights.keys != setOf(BOSS_ARENA_ROLL)))) {
            val reason = if (world == null) "world '${schedule.world}' isn't loaded" else "event-schedule.events has no events"
            plugin.logger.warning("Scheduled event skipped: $reason.")
            requester?.let { plugin.tellText(it, "admin.events.schedule-cant", "reason" to reason) }
            return
        }
        val key = forced ?: run {
            var roll = ThreadLocalRandom.current().nextInt(weights.values.sum())
            weights.entries.first { (_, weight) -> roll -= weight; roll < 0 }.key
        }
        if (key == BOSS_ARENA_ROLL && arenas != null) {
            Bukkit.getGlobalRegionScheduler().execute(plugin) {
                var pick = ThreadLocalRandom.current().nextInt(arenas.arenas.values.sum())
                val arena = arenas.arenas.entries.first { (_, weight) -> pick -= weight; pick < 0 }.key
                val problem = plugin.instances.openScheduled(arena, arenas.difficulty, arenas.joinSeconds)
                if (problem == null) {
                    plugin.logger.info("Scheduled boss arena $arena opened (${arenas.joinSeconds} s to join).")
                    requester?.let { plugin.tellText(it, "admin.events.arena-opened", "arena" to arena, "seconds" to arenas.joinSeconds) }
                    return@execute
                }
                // No arena now (instances off, the server's runs are full, ...): an event instead.
                plugin.logger.warning("Scheduled boss arena $arena skipped ($problem); rolling an event instead.")
                requester?.let { plugin.tellText(it, "admin.events.arena-failed", "arena" to arena, "problem" to problem) }
                if (schedule.weights.isEmpty() || (!useAreas && world == null)) return@execute
                arenaFailed = true
                launchScheduled(requester, 0)
            }
            return
        }
        val spec = plugin.eventSpecs.getValue(key)
        val (spot, problem) = scheduledSpot(schedule, key)
        if (spot == null) {
            plugin.logger.warning("Scheduled event skipped: $problem.")
            requester?.let { plugin.tellText(it, "admin.events.schedule-cant", "reason" to problem) }
            return
        }
        val spotWorld = spot.world
        val x = spot.x
        val z = spot.z
        spotWorld.getChunkAtAsync(x shr 4, z shr 4).whenComplete { _, error ->
            if (error != null) { retryScheduled(requester, attempt, "chunk load failed", forced); return@whenComplete }
            Bukkit.getRegionScheduler().execute(plugin, spotWorld, x shr 4, z shr 4) {
                val world = spotWorld
                if (plugin.noSpawnZones.blocking(world, x + 0.5, z + 0.5, extra = schedule.radius.toDouble()) != null) {
                    retryScheduled(requester, attempt, "too close to a no-spawn zone", forced); return@execute
                }
                // An area with a y: the floor at or just below it (an island in the void has no "highest block" below).
                val y = spot.y?.let { top -> (top downTo top - 24).firstOrNull { it > world.minHeight && canStandOn(world, x, it, z) } }
                    ?: world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES)
                if (!canStandOn(world, x, y, z)) { retryScheduled(requester, attempt, "no open ground (water, lava or void)", forced); return@execute }
                val center = Location(world, x + 0.5, y + 1.0, z + 0.5)
                val biome = runCatching { center.block.biome.key.key.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) } }.getOrDefault("")
                val locationText = placeText(x, z, biome)
                Bukkit.getGlobalRegionScheduler().execute(plugin) {
                    val started = launch(spec, center, schedule.radius, locationText, null)
                    plugin.logger.info(if (started) "Scheduled event ${spec.key} started at $locationText." else "Scheduled event ${spec.key} was already running.")
                    requester?.let { if (started) plugin.tellText(it, "admin.events.scheduled-started", "event" to spec.name, "location" to locationText)
                        else plugin.tellText(it, "admin.events.scheduled-running", "event" to spec.name) }
                }
            }
        }
    }

    private class Spot(val world: World, val x: Int, val z: Int, val y: Int?)

    /**
     * Where a scheduled [key] goes: a random spot between min- and max-distance from the center, or (with areas)
     * somewhere in one of the areas that take it. Null and why when there's none.
     */
    private fun scheduledSpot(schedule: ScheduleSpec, key: String): Pair<Spot?, String> {
        val random = ThreadLocalRandom.current()
        val angle = random.nextDouble(0.0, Math.PI * 2)
        if (schedule.areas.isEmpty()) {
            val world = Bukkit.getWorld(schedule.world) ?: return null to "world '${schedule.world}' isn't loaded"
            val distance = random.nextDouble(schedule.minDistance.toDouble(), schedule.maxDistance.toDouble() + 1)
            return Spot(world, floor(schedule.centerX + cos(angle) * distance).toInt(), floor(schedule.centerZ + sin(angle) * distance).toInt(), null) to ""
        }
        val fits = schedule.areas.filter { it.events.isEmpty() || key in it.events }
        if (fits.isEmpty()) return null to "no area in event-schedule.areas takes '$key'"
        var roll = random.nextInt(fits.sumOf { it.chance })
        val area = fits.first { roll -= it.chance; roll < 0 }
        val world = Bukkit.getWorld(area.world) ?: return null to "area '${area.key}': world '${area.world}' isn't loaded"
        // Evenly over the circle, not bunched in the middle.
        val distance = if (area.spread > 0) kotlin.math.sqrt(random.nextDouble()) * area.spread else 0.0
        return Spot(world, floor(area.x + 0.5 + cos(angle) * distance).toInt(), floor(area.z + 0.5 + sin(angle) * distance).toInt(), area.y) to ""
    }

    /** /event schedule now <what>: that event at a scheduled spot, or that boss arena opened for everyone. */
    private fun forceScheduled(sender: CommandSender, what: String) {
        if (what in plugin.eventSpecs) {
            sender.reply("admin.events.starting-scheduled", "event" to plugin.eventSpecs.getValue(what).name)
            launchScheduled(sender, 0, what)
            return
        }
        val arenas = plugin.schedule.bossArenas
        Bukkit.getGlobalRegionScheduler().execute(plugin) {
            val join = arenas?.joinSeconds ?: 120
            val problem = plugin.instances.openScheduled(what, arenas?.difficulty ?: "normal", join)
            if (problem == null) plugin.tellText(sender, "admin.events.arena-opened", "arena" to what, "seconds" to join)
            else plugin.tellText(sender, "admin.events.not-event-or-arena", "what" to what, "problem" to problem)
        }
    }

    private fun retryScheduled(requester: CommandSender?, attempt: Int, reason: String, forced: String? = null) {
        if (attempt < 12) { launchScheduled(requester, attempt + 1, forced); return }
        plugin.logger.warning("Scheduled event skipped: couldn't find open ground after 12 tries ($reason).")
        requester?.let { plugin.tellText(it, "admin.events.no-ground-scheduled", "tries" to 12) }
    }

    /**
     * Stops events and the schedule's boss arenas (they're started the same way). [eventKey] null or "all" = all
     * of them, "arena" = the boss arenas only, else that event or that arena type.
     */
    fun stop(sender: CommandSender, eventKey: String?) {
        Bukkit.getGlobalRegionScheduler().execute(plugin) {
            val key = eventKey?.lowercase()?.takeIf { it != "all" }
            val targets = when (key) {
                null -> active.values.toList()
                "arena", "arenas" -> emptyList()
                else -> listOfNotNull(active[key])
            }
            targets.forEach { end(it, EndReason.STOPPED) }
            val arenas = when {
                key == null || key == "arena" || key == "arenas" -> plugin.instances.stopScheduled(null)
                targets.isEmpty() -> plugin.instances.stopScheduled(key)
                else -> emptyList()
            }
            val names = targets.map { it.spec.name } + arenas
            if (names.isEmpty()) {
                when (key) {
                    null -> plugin.tellText(sender, "admin.events.nothing-running")
                    "arena", "arenas" -> plugin.tellText(sender, "admin.events.no-arenas-running")
                    else -> plugin.tellText(sender, "admin.events.not-running", "event" to eventKey,
                        "running" to (active.keys + plugin.instances.scheduledKeys()).joinToString(", ").ifEmpty { t("admin.events.nothing") })
                }
                return@execute
            }
            plugin.tellText(sender, "admin.events.stopped", "names" to names.joinToString(", "),
                "mobs" to if (targets.isNotEmpty()) Texts.parse("admin.events.stopped-mobs") else Component.empty(),
                "arenas" to if (arenas.isNotEmpty()) Texts.parse("admin.events.stopped-arenas") else Component.empty())
        }
    }

    /** "X 120, Z -40 (Plains)" for <location> in the announcements (messages.yml events.location). */
    private fun placeText(x: Int, z: Int, biome: String): String =
        if (biome.isEmpty()) t("events.location", "x" to x, "z" to z) else t("events.location-biome", "x" to x, "z" to z, "biome" to biome)

    /** Ends every event, e.g. before a reload. */
    fun stopAll() = active.values.toList().forEach { end(it, EndReason.STOPPED) }

    /** Plugin disable: no announcements; on Paper the mobs can be removed right away (Folia relies on load cleanup). */
    fun shutdown(folia: Boolean) {
        scheduleTask?.cancel()
        active.values.toList().forEach { event ->
            event.active = false
            event.task?.cancel()
            hideBar(event)
            if (!folia) (event.alive + event.droppedItems).forEach { id -> Bukkit.getEntity(id)?.remove() }
        }
        active.clear()
    }

    // ---------------------------------------------------------------- spawning

    private fun queueSpawn(event: ActiveEvent, profile: MobProfile, boss: Boolean = false) {
        event.pending.incrementAndGet()
        event.pendingByProfile.computeIfAbsent(profile.key) { AtomicInteger() }.incrementAndGet()
        attemptSpawn(event, profile, 0, boss)
    }

    /** Picks a random point, loads its chunk in the background, then spawns on the ground there (retrying elsewhere). */
    private fun attemptSpawn(event: ActiveEvent, profile: MobProfile, attempt: Int, boss: Boolean) {
        if (!event.active) { finishAttempt(event, profile); return }
        val random = ThreadLocalRandom.current()
        val angle = random.nextDouble(0.0, Math.PI * 2)
        val minFraction = (MIN_DISTANCE_FROM_CENTER / event.radius).let { it * it }.coerceAtMost(0.5)
        val distance = sqrt(random.nextDouble(minFraction, 1.0)) * event.radius
        val x = event.centerX + cos(angle) * distance
        val z = event.centerZ + sin(angle) * distance
        val blockX = floor(x).toInt()
        val blockZ = floor(z).toInt()
        event.world.getChunkAtAsync(blockX shr 4, blockZ shr 4).whenComplete { _, error ->
            if (error != null) {
                plugin.logger.log(Level.WARNING, "Could not load a chunk for ${event.spec.name}", error)
                retryOrGiveUp(event, profile, attempt, boss)
                return@whenComplete
            }
            Bukkit.getRegionScheduler().execute(plugin, event.world, blockX shr 4, blockZ shr 4) {
                if (!event.active) { finishAttempt(event, profile); return@execute }
                val spot = runCatching { groundSpot(event, blockX, blockZ) }.getOrNull()
                if (spot == null) { retryOrGiveUp(event, profile, attempt, boss); return@execute }
                try {
                    val mob = plugin.spawnProfile(profile, spot) { entity ->
                        entity.addScoreboardTag(event.tag)
                        entity.addScoreboardTag("femmobs.event.${event.spec.key}")
                        entity.removeWhenFarAway = false
                        event.alive.add(entity.uniqueId)
                        event.profileOf[entity.uniqueId] = profile.key
                    }
                    if (!mob.isValid) {
                        // A protection plugin (Lands, WorldGuard, ...) blocked it: don't count a mob that isn't
                        // there (the event could never be cleared), try another spot.
                        event.alive.remove(mob.uniqueId)
                        event.profileOf.remove(mob.uniqueId)
                        retryOrGiveUp(event, profile, attempt, boss)
                        return@execute
                    }
                    if (event.spec.glowing) makeGlow(mob)
                    if (boss) event.bossIds.add(mob.uniqueId)
                    event.spawned.incrementAndGet()
                } catch (failure: Throwable) {
                    plugin.logger.log(Level.WARNING, "Failed to spawn '${profile.key}' for ${event.spec.name}", failure)
                }
                finishAttempt(event, profile)
            }
        }
    }

    /**
     * Two independent ways, applied after the mob is in the world: the glowing flag (set again one tick
     * later in case anything reset it during spawning) and an infinite, hidden Glowing effect.
     */
    private fun makeGlow(mob: LivingEntity) {
        mob.isGlowing = true
        mob.addPotionEffect(PotionEffect(PotionEffectType.GLOWING, PotionEffect.INFINITE_DURATION, 0, false, false, false))
        mob.scheduler.runDelayed(plugin, { if (mob.isValid) mob.isGlowing = true }, null, 1L)
    }

    private fun retryOrGiveUp(event: ActiveEvent, profile: MobProfile, attempt: Int, boss: Boolean) {
        if (event.active && attempt < MAX_SPAWN_ATTEMPTS) attemptSpawn(event, profile, attempt + 1, boss) else finishAttempt(event, profile)
    }

    private fun finishAttempt(event: ActiveEvent, profile: MobProfile) {
        event.pendingByProfile[profile.key]?.decrementAndGet()
        if (event.pending.decrementAndGet() == 0) Bukkit.getGlobalRegionScheduler().execute(plugin) { checkFinished(event) }
    }

    /**
     * Ground to stand on at this column: the surface when it is near the event's height, otherwise the closest
     * open floor around that height (so caves and the Nether's roof don't put mobs in the wrong place).
     */
    private fun groundSpot(event: ActiveEvent, x: Int, z: Int): Location? {
        val world = event.world
        if (plugin.noSpawnZones.blocking(world, x + 0.5, z + 0.5) != null) return null
        val baseY = floor(event.centerY).toInt()
        val surface = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES)
        val candidates = if (abs(surface - baseY) <= SURFACE_TOLERANCE) listOf(surface)
            else (baseY + 12 downTo baseY - 24).toList()
        val groundY = candidates.firstOrNull { y -> y > world.minHeight && y < world.maxHeight - 2 && canStandOn(world, x, y, z) } ?: return null
        val spot = Location(world, x + 0.5, groundY + 1.0, z + 0.5, ThreadLocalRandom.current().nextFloat() * 360f, 0f)
        if (spot.getNearbyPlayers(MIN_DISTANCE_FROM_PLAYERS).isNotEmpty()) return null
        return spot
    }

    private fun canStandOn(world: World, x: Int, y: Int, z: Int): Boolean {
        val ground = world.getBlockAt(x, y, z)
        if (!ground.type.isSolid || ground.isLiquid || Tag.LEAVES.isTagged(ground.type)) return false
        return (1..2).all { dy ->
            val block = world.getBlockAt(x, y + dy, z)
            block.isPassable && !block.isLiquid && block.type != Material.FIRE
        }
    }

    // ---------------------------------------------------------------- lifecycle

    /** Runs every second on the global region. */
    private fun tick(event: ActiveEvent) {
        if (!event.active) return
        val left = event.secondsLeft
        if (left <= 0) { end(event, EndReason.TIME); return }
        event.spec.warningsSeconds.firstOrNull { it >= left && it !in event.warned }?.let { warning ->
            event.spec.warningsSeconds.filter { it >= left }.forEach(event.warned::add)
            broadcast(mini.deserialize(ChatMessages.labeled(event.spec.messages.warning), event.resolver()))
        }
        scale(event)
        if (event.spec.mode == EventMode.KEEP_POPULATION && ++event.secondsSinceRespawn >= event.spec.respawnSeconds) {
            event.secondsSinceRespawn = 0
            if (event.spec.exact) {
                // Replace each profile up to its exact amount (a dead grunt comes back as a grunt).
                var budget = MAX_RESPAWNS_PER_CYCLE
                event.spec.roster.forEach { entry ->
                    val missing = ((entry.amount!! * event.mobScale).roundToInt() - event.countOf(entry.profile)).coerceAtMost(budget)
                    repeat(missing.coerceAtLeast(0)) { queueSpawn(event, entry.profile) }
                    budget -= missing.coerceAtLeast(0)
                }
            } else {
                val missing = (event.spec.mobs * event.mobScale).roundToInt() - event.alive.size - event.pending.get()
                repeat(missing.coerceIn(0, MAX_RESPAWNS_PER_CYCLE)) { queueSpawn(event, event.spec.pickProfile()) }
            }
        }
        updateBar(event, left)
    }

    /** Grows the event when more players are fighting it than it was last sized for. Global region, every second. */
    private fun scale(event: ActiveEvent) {
        val scaling = plugin.eventScaling
        if (!scaling.enabled || !event.spec.scales) return
        if (System.currentTimeMillis() - event.startedAt < scaling.startAfterSeconds * 1000L) return
        // Players who logged off stay in the set (the range check only sees online players), so count online ones.
        event.fighters.removeIf { Bukkit.getPlayer(it) == null }
        val players = event.fighters.size
        if (players <= event.scaledFor) return
        event.scaledFor = players
        event.bossHealth = scaling.bossMultiplier(players)
        // Never past max-mobs-per-wave, in any mode.
        event.mobScale = min(scaling.mobMultiplier(players, event.spec.mobsPerPlayer), plugin.maxMobsPerEvent.toDouble() / event.spec.mobs).coerceAtLeast(1.0)
        if (event.spec.mode == EventMode.FIXED) {
            val target = (event.spec.mobs * event.mobScale).roundToInt().coerceAtMost(plugin.maxMobsPerEvent)
            val add = target - event.spec.mobs - event.scaledExtra
            if (add > 0) {
                event.scaledExtra += add
                repeat(add) { queueSpawn(event, pickForScaling(event.spec)) }
            }
        }
        val text = event.spec.messages.scaled
        if (text.isNotBlank()) {
            val line = mini.deserialize(text, event.resolver(
                Placeholder.unparsed("players", players.toString()),
                Placeholder.unparsed("boss-health", "%.1f".format(java.util.Locale.ROOT, event.bossHealth)),
            ))
            event.fighters.mapNotNull(Bukkit::getPlayer).forEach { player -> player.scheduler.run(plugin, { player.sendMessage(line) }, null) }
        }
    }

    /** Extra mobs for more players follow the roster: its weights, or its exact amounts as weights. */
    private fun pickForScaling(spec: EventSpec): MobProfile {
        if (!spec.exact) return spec.pickProfile()
        var roll = ThreadLocalRandom.current().nextInt(spec.roster.sumOf { it.amount!! })
        for (entry in spec.roster) { roll -= entry.amount!!; if (roll < 0) return entry.profile }
        return spec.roster.last().profile
    }

    /** Effective health multiplier of an event boss (1 for anything else). */
    fun healthMultiplier(entity: Entity): Double {
        val event = eventFor(entity) ?: return 1.0
        return if (entity.uniqueId in event.bossIds) event.bossHealth else 1.0
    }

    /** A scaled event boss takes proportionally less damage: the same as more health, without vanilla's cap. */
    fun onBossHurt(damage: org.bukkit.event.entity.EntityDamageEvent) {
        val multiplier = healthMultiplier(damage.entity)
        if (multiplier > 1.0) damage.damage = damage.damage / multiplier
    }

    private fun updateBar(event: ActiveEvent, left: Long) {
        event.bar.name(mini.deserialize(event.spec.messages.bossBar, event.resolver(Placeholder.unparsed("time", clockTime(left)))))
        event.bar.progress((left.toFloat() / event.spec.durationSeconds).coerceIn(0f, 1f))
        val range = (event.radius + BAR_EXTRA_RANGE).toDouble()
        Bukkit.getOnlinePlayers().forEach { player ->
            // Location is read on the player's own thread.
            player.scheduler.run(plugin, {
                val loc = player.location
                val dx = loc.x - event.centerX
                val dz = loc.z - event.centerZ
                val inside = event.active && loc.world == event.world && dx * dx + dz * dz <= range * range
                if (inside && event.viewers.add(player.uniqueId)) player.showBossBar(event.bar)
                else if (!inside && event.viewers.remove(player.uniqueId)) player.hideBossBar(event.bar)
                val fighting = inside && !player.isDead &&
                    (player.gameMode == org.bukkit.GameMode.SURVIVAL || player.gameMode == org.bukkit.GameMode.ADVENTURE)
                if (fighting) event.fighters.add(player.uniqueId) else event.fighters.remove(player.uniqueId)
            }, null)
        }
    }

    private fun checkFinished(event: ActiveEvent) {
        if (!event.active || event.pending.get() != 0 || event.alive.isNotEmpty()) return
        if (event.spawned.get() == 0) { end(event, EndReason.FAILED); return }
        if (event.spec.mode == EventMode.FIXED) end(event, EndReason.CLEARED)
    }

    private fun end(event: ActiveEvent, reason: EndReason) {
        if (!event.active) return
        event.active = false
        event.task?.cancel()
        active.remove(event.spec.key, event)
        // Counted before they're removed (the report's mobs-left used to be read after, so always 0).
        val left = event.remainingMobs
        // Out of time with mobs left: say which ones, and where, so a mob nobody could find shows up in the log.
        if (reason == EndReason.TIME && event.spec.mode == EventMode.FIXED && event.alive.isNotEmpty()) {
            val names = event.alive.groupingBy { event.profileOf[it] ?: "unknown" }.eachCount()
            plugin.logger.info("${event.spec.name} ran out of time with ${event.alive.size} mob(s) left: ${names.entries.joinToString(", ") { "${it.value}x ${it.key}" }}" +
                (if (event.pending.get() > 0) ", ${event.pending.get()} still spawning" else "") + ".")
        }
        event.alive.toList().forEach { id ->
            val entity = Bukkit.getEntity(id)
            if (entity == null) { if (reason == EndReason.TIME) plugin.logger.info("  ${event.spec.key}: mob $id wasn't loaded (gone without dying, or in an unloaded chunk)."); return@forEach }
            entity.scheduler.run(plugin, { _ ->
                if (reason == EndReason.TIME) entity.location.let { l ->
                    plugin.logger.info("  ${event.spec.key}: ${plugin.profileOf(entity)?.key ?: entity.type.name.lowercase()} at ${l.blockX} ${l.blockY} ${l.blockZ} " +
                        "(${l.distance(Location(l.world, event.centerX, l.y, event.centerZ)).roundToInt()} blocks from the center)")
                }
                entity.remove()
            }, null)
        }
        event.alive.clear()
        hideBar(event)
        val messages = event.spec.messages
        // Everything about the end goes into one chat line.
        var line = mini.deserialize(ChatMessages.labeled(when (reason) {
            EndReason.TIME -> messages.endTime
            EndReason.CLEARED -> messages.endCleared
            EndReason.STOPPED, EndReason.FAILED -> messages.endStopped
        }), event.resolver())
        if (reason == EndReason.FAILED) {
            event.starter?.let(Bukkit::getPlayer)?.let { plugin.tellText(it, "admin.events.no-ground", "event" to event.spec.name, "radius" to event.radius) }
        } else {
            leaderboard(event)?.let { line = line.append(it) }
        }
        // Rewards only for a won event: cleared, or survived to the end in keep-population mode.
        val won = reason == EndReason.CLEARED || (reason == EndReason.TIME && event.spec.mode == EventMode.KEEP_POPULATION)
        plugin.fights.finish(event.tag, reason.name.lowercase(), won, event.scaledFor, event.bossHealth, event.mobScale,
            event.spawned.get(), left, event.kills.mapValues { it.value.get() })
        if (won) giveRewards(event)?.let { line = line.append(it) }
        scheduleDropCleanup(event)?.let { line = line.append(it) }
        broadcast(line)
    }

    /** Runs on the global region, which may dispatch console commands. Returns the part for the end line. */
    private fun giveRewards(event: ActiveEvent): Component? {
        val rewards = event.spec.rewards ?: return null
        val online = event.participants.keys.mapNotNull { Bukkit.getPlayer(it) }
        if (event.participants.size < rewards.minPlayers) {
            return if (event.participants.isEmpty()) null else mini.deserialize(event.spec.messages.rewardsSolo,
                event.resolver(Placeholder.unparsed("min", rewards.minPlayers.toString())))
        }
        fun run(commands: List<String>, player: Player): List<String> = RewardCommands.run(plugin, commands, player)
        val topId = event.kills.entries.filter { event.participants.containsKey(it.key) }.maxByOrNull { it.value.get() }?.key
        val top = topId?.let(Bukkit::getPlayer)
        for (player in online) {
            val got = run(rewards.everyone, player).toMutableList()
            if (player == top) got += run(rewards.top, player).map { "$it (top killer)" }
            // Only the player sees what they got; the server-wide end line just says how many were rewarded.
            if (got.isNotEmpty() && event.spec.messages.rewardsReceived.isNotEmpty()) {
                player.sendMessage(mini.deserialize(event.spec.messages.rewardsReceived,
                    event.resolver(Placeholder.unparsed("items", got.joinToString(", ")))))
            }
        }
        return mini.deserialize(event.spec.messages.rewards, event.resolver(
            Placeholder.unparsed("count", online.size.toString()),
            Placeholder.unparsed("player", top?.name ?: event.killerNames[topId] ?: "nobody"),
        ))
    }

    /** Schedules removal of the regular mobs' leftover drops; returns the part for the end line. */
    private fun scheduleDropCleanup(event: ActiveEvent): Component? {
        val seconds = event.spec.dropCleanupSeconds
        val drops = event.droppedItems.toList()
        if (seconds <= 0 || drops.isEmpty()) return null
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, {
            drops.forEach { id -> Bukkit.getEntity(id)?.let { item -> item.scheduler.run(plugin, { item.remove() }, null) } }
        }, seconds * 20L)
        return mini.deserialize(event.spec.messages.dropCleanup, event.resolver(Placeholder.unparsed("seconds", seconds.toString())))
    }

    private fun leaderboard(event: ActiveEvent): Component? {
        if (event.spec.leaderboardSize <= 0 || event.kills.isEmpty()) return null
        val top = event.kills.entries.sortedByDescending { it.value.get() }.take(event.spec.leaderboardSize)
        val entries = Component.join(
            net.kyori.adventure.text.JoinConfiguration.separator(Texts.parse("events.leaderboard-separator")),
            top.map { (id, kills) ->
                mini.deserialize(event.spec.messages.leaderboardEntry, TagResolver.resolver(
                    Placeholder.unparsed("player", event.killerNames[id] ?: "?"),
                    Placeholder.unparsed("kills", kills.get().toString()),
                ))
            },
        )
        return mini.deserialize(event.spec.messages.leaderboard, event.resolver(Placeholder.component("entries", entries)))
    }

    private fun hideBar(event: ActiveEvent) {
        event.viewers.toList().forEach { id -> Bukkit.getPlayer(id)?.hideBossBar(event.bar) }
        event.viewers.clear()
    }

    private fun broadcast(message: Component) = Bukkit.getServer().sendMessage(message)

    // ---------------------------------------------------------------- tracking (called from the plugin's listeners)

    private fun eventFor(entity: Entity): ActiveEvent? {
        val tags = entity.scoreboardTags
        return active.values.firstOrNull { it.tag in tags }
    }

    /** The boss of a running event (for example the Dreadbound in its Assault). */
    fun isEventBoss(entity: Entity): Boolean = eventFor(entity)?.bossIds?.contains(entity.uniqueId) == true

    /** True when the entity belongs to an event that is still running (so it isn't a leftover). */
    fun ownsEntity(entity: Entity) = eventFor(entity) != null

    /** A player hurt an event mob (directly or with a projectile): they count as taking part. */
    fun onDamage(victim: Entity, player: Player) {
        val event = eventFor(victim) ?: return
        if (victim.uniqueId in event.alive) event.participants[player.uniqueId] = player.name
    }

    fun onDeath(entity: Entity, killer: Player?) {
        val event = eventFor(entity) ?: return
        if (killer != null && entity.uniqueId in event.alive) {
            event.kills.computeIfAbsent(killer.uniqueId) { AtomicInteger() }.incrementAndGet()
            event.killerNames[killer.uniqueId] = killer.name
        }
        onGone(entity)
    }

    fun onGone(entity: Entity) {
        val event = eventFor(entity) ?: return
        if (!event.alive.remove(entity.uniqueId)) return
        event.profileOf.remove(entity.uniqueId)
        if (event.alive.isEmpty() && event.pending.get() == 0) Bukkit.getGlobalRegionScheduler().execute(plugin) { checkFinished(event) }
    }

    /**
     * Runs after other plugins (FemItems) added their loot. Drops of regular event mobs are re-dropped as
     * tracked items so they can be cleaned up after the event; bosses' drops are left alone.
     */
    fun onDeathDrops(death: EntityDeathEvent) {
        val entity = death.entity
        val event = eventFor(entity) ?: return
        if (event.spec.dropCleanupSeconds <= 0 || entity.uniqueId in event.bossIds || plugin.profileOf(entity)?.boss != null) return
        val drops = death.drops.toList()
        if (drops.isEmpty()) return
        death.drops.clear()
        drops.forEach { stack ->
            entity.world.dropItemNaturally(entity.location, stack) { item ->
                item.addScoreboardTag(DROP_TAG)
                event.droppedItems.add(item.uniqueId)
            }
        }
    }

    /** Tracked drops never merge with other items, so cleanup can't take a player's own items with them. */
    fun onItemMerge(merge: ItemMergeEvent) {
        if (DROP_TAG in merge.entity.scoreboardTags || DROP_TAG in merge.target.scoreboardTags) merge.isCancelled = true
    }

    /** A boss in an event summoned a minion: it belongs to the same event. Returns false if the boss isn't in one. */
    fun adopt(boss: Entity, minion: LivingEntity): Boolean {
        val event = eventFor(boss) ?: return false
        minion.addScoreboardTag(event.tag)
        minion.addScoreboardTag("femmobs.event.${event.spec.key}")
        minion.removeWhenFarAway = false
        if (event.spec.glowing) makeGlow(minion)
        event.alive.add(minion.uniqueId)
        return true
    }

    fun onTransform(transform: EntityTransformEvent) {
        val event = eventFor(transform.entity) ?: return
        if (transform.entity.uniqueId !in event.alive) return
        val profileKey = event.profileOf[transform.entity.uniqueId]
        transform.transformedEntities.forEach { converted ->
            converted.addScoreboardTag(event.tag)
            event.alive.add(converted.uniqueId)
            profileKey?.let { event.profileOf[converted.uniqueId] = it }
        }
    }

    companion object {
        /** Prefix of the per-event tag on event mobs; the restart cleanup removes leftovers that carry it. */
        const val EVENT_TAG_PREFIX = "femmobs_"
        /** Marks items dropped by regular event mobs (removed after the event). */
        const val DROP_TAG = "femmobs.event_drop"
        const val MIN_RADIUS = 5
        /** /event start without a radius. */
        val DEFAULT_RADIUS: Int get() = Tuning.current.eventDefaultRadius
        private const val MIN_DISTANCE_FROM_CENTER = 3.0
        private val MIN_DISTANCE_FROM_PLAYERS: Double get() = Tuning.current.eventSpawnDistanceFromPlayers
        private const val MAX_SPAWN_ATTEMPTS = 10
        private const val SURFACE_TOLERANCE = 24
        private val MAX_RESPAWNS_PER_CYCLE: Int get() = Tuning.current.eventRespawnsPerSecond
        private val BAR_EXTRA_RANGE: Int get() = Tuning.current.eventBarExtraRange

        fun humanTime(seconds: Long): String {
            val minutes = seconds / 60
            val rest = seconds % 60
            return when {
                minutes == 0L -> t(if (rest == 1L) "units.second" else "units.seconds", "n" to rest)
                rest == 0L -> t(if (minutes == 1L) "units.minute" else "units.minutes", "n" to minutes)
                else -> t("units.minutes-seconds", "m" to minutes, "s" to rest)
            }
        }

        fun clockTime(seconds: Long) = "%d:%02d".format(seconds / 60, seconds % 60)

        /** "2.7%" with one decimal (weights are relative, so integer division would show 2% as 1%). */
        fun percent(weight: Int, total: Int) = "%.1f%%".format(java.util.Locale.ROOT, weight * 100.0 / total.coerceAtLeast(1))
    }
}

/** Console reward commands shared by events and instances. */
object RewardCommands {
    private val VANILLA_REWARD_VERBS = setOf("give", "xp", "experience", "effect")
    private val plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()

    /**
     * Runs [commands] (with `<player>` replaced) for [player] on the global region; returns what they got, for
     * their private reward message. Each command's output is logged, so a failing give shows up.
     */
    fun run(plugin: FemMobsPlugin, commands: List<String>, player: Player, scale: Double = 1.0): List<String> = commands.mapNotNull { template ->
        val command = scaled(vanilla(template.replace("<player>", player.name)), scale)
        val feedback = mutableListOf<String>()
        val sender = Bukkit.createCommandSender { feedback += plain.serialize(it) }
        val found = runCatching { Bukkit.dispatchCommand(sender, command) }
            .onSuccess { found ->
                val output = feedback.joinToString(" | ").ifEmpty { "no output" }
                if (found) plugin.logger.info("Reward for ${player.name}: /$command -> $output")
                else plugin.logger.warning("Reward command not found: /$command")
            }
            .onFailure { plugin.logger.log(Level.WARNING, "Reward command failed: /$command", it) }
            .getOrDefault(false)
        if (found) describe(command) else null
    }

    /** Multiplies the amount of a give or `xp add` command (at least 1); other commands are left as they are. */
    fun scaled(command: String, scale: Double): String {
        if (scale == 1.0) return command
        val args = command.split(' ').toMutableList()
        val verb = args.firstOrNull()?.removePrefix("minecraft:")?.lowercase()
        val index = when {
            verb == "give" -> 3
            (verb == "xp" || verb == "experience") && args.getOrNull(1)?.lowercase() == "add" -> 3
            else -> return command
        }
        if (verb == "give" && args.size == 3) args += "1"
        val amount = args.getOrNull(index)?.toIntOrNull() ?: return command
        args[index] = Math.round(amount * scale).toInt().coerceAtLeast(1).toString()
        return args.joinToString(" ")
    }

    /**
     * Bare `give`/`xp` run the vanilla commands: the reward lines use vanilla syntax (`xp add ... levels`), and
     * plugins like EssentialsX or CMI replace those commands with their own syntax, so the rewards silently failed.
     */
    fun vanilla(command: String): String {
        val verb = command.substringBefore(' ').lowercase()
        return if (verb in VANILLA_REWARD_VERBS) "minecraft:$command" else command
    }

    /**
     * A short text for a reward command (`give <p> minecraft:emerald 4` -> "4x Emerald", `xp add <p> 3 levels`
     * -> "3 XP levels"), or null for commands it can't describe, which are left out of the player's message.
     */
    fun describe(command: String): String? {
        val args = command.removePrefix("minecraft:").split(' ').filter { it.isNotEmpty() }
        return when (args.firstOrNull()?.lowercase()) {
            "give" -> {
                val id = args.getOrNull(2)?.substringBefore('[')?.substringBefore('{')?.substringAfter(':') ?: return null
                val name = id.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
                t("units.item", "amount" to (args.getOrNull(3)?.toIntOrNull() ?: 1), "item" to name)
            }
            "xp", "experience" -> {
                if (args.getOrNull(1)?.lowercase() != "add") return null
                val amount = args.getOrNull(3)?.toIntOrNull() ?: return null
                if (args.getOrNull(4)?.lowercase() == "levels") t(if (amount == 1) "units.xp-level" else "units.xp-levels", "amount" to amount)
                else t("units.xp", "amount" to amount)
            }
            else -> null
        }
    }
}
