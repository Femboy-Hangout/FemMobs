package dev.femmobs

import org.bukkit.configuration.ConfigurationSection

/**
 * `advanced:` in config.yml: distances and limits that used to be fixed in code. Most servers never change them;
 * a value that's left out uses the default here (the old fixed value). Read on every use, replaced as a whole on
 * reload, so a reload never mixes old and new values.
 */
class Tuning(
    /** /event start without a radius. */
    val eventDefaultRadius: Int = 25,
    /** Keep-alive events: most mobs brought back per second. */
    val eventRespawnsPerSecond: Int = 5,
    /** Event mobs never appear closer than this to a player. */
    val eventSpawnDistanceFromPlayers: Double = 3.0,
    /** The event boss bar shows this many blocks past the event's radius. */
    val eventBarExtraRange: Int = 16,
    /** A boss ability's action-bar text reaches players this close to the boss. */
    val bossMessageRange: Double = 24.0,
    /** Boss loot skips a winner who is farther than this from the boss. */
    val bossLootRange: Double = 96.0,
    /** Structure mobs farther than this outside their structure are removed (they come back later). */
    val structureLeash: Double = 32.0,
    /** /structure reset finds structures this close. */
    val structureResetRange: Double = 128.0,
    /** Mob stacking merges mobs within this range of each player on every check, at most [stackingSweepLimit]. */
    val stackingSweepRange: Double = 32.0,
    val stackingSweepLimit: Int = 200,
    /** Players see NPCs within this many blocks. */
    val npcViewDistance: Double = 48.0,
    /** /femmobs cleanup looks this far around each player. */
    val cleanupRange: Double = 64.0,
    /** /villager apply reaches the villager you look at this far away. */
    val traderApplyRange: Int = 8,
) {
    companion object {
        @Volatile var current = Tuning()
            private set

        fun load(section: ConfigurationSection?) {
            val d = Tuning()
            fun num(key: String, default: Double, min: Double, max: Double) = (section?.getDouble(key, default) ?: default).coerceIn(min, max)
            fun int(key: String, default: Int, min: Int, max: Int) = (section?.getInt(key, default) ?: default).coerceIn(min, max)
            current = Tuning(
                eventDefaultRadius = int("event-default-radius", d.eventDefaultRadius, EventFeature.MIN_RADIUS, 1000),
                eventRespawnsPerSecond = int("event-respawns-per-second", d.eventRespawnsPerSecond, 1, 100),
                eventSpawnDistanceFromPlayers = num("event-spawn-distance-from-players", d.eventSpawnDistanceFromPlayers, 0.0, 32.0),
                eventBarExtraRange = int("event-bar-extra-range", d.eventBarExtraRange, 0, 256),
                bossMessageRange = num("boss-message-range", d.bossMessageRange, 1.0, 256.0),
                bossLootRange = num("boss-loot-range", d.bossLootRange, 8.0, 512.0),
                structureLeash = num("structure-leash", d.structureLeash, 4.0, 256.0),
                structureResetRange = num("structure-reset-range", d.structureResetRange, 16.0, 512.0),
                stackingSweepRange = num("stacking-sweep-range", d.stackingSweepRange, 4.0, 128.0),
                stackingSweepLimit = int("stacking-sweep-limit", d.stackingSweepLimit, 10, 2000),
                npcViewDistance = num("npc-view-distance", d.npcViewDistance, 8.0, 128.0),
                cleanupRange = num("cleanup-range", d.cleanupRange, 8.0, 256.0),
                traderApplyRange = int("trader-apply-range", d.traderApplyRange, 2, 32),
            )
        }
    }
}
