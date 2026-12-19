package dev.femmobs

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.command.CommandSender
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class FightReportSettings(val enabled: Boolean, val keepDays: Int)

fun loadFightReports(section: ConfigurationSection?) = FightReportSettings(
    enabled = section?.getBoolean("enabled", true) ?: true,
    keepDays = (section?.getInt("keep-days", 30) ?: 30).coerceIn(0, 3650),
)

/**
 * Records real events (invasions and boss battles) as they are played and saves one report per event to
 * plugins/FemMobs/fights/. Players are anonymous: "Player 1", "Player 2", ... in the order they joined that fight,
 * with no names or UUIDs saved, so reports can't be linked to a person or to each other. Their gear is kept,
 * because that's what the numbers are compared by. `/femmobs fights [days]` averages the saved reports.
 */
class FightRecorder(private val plugin: FemMobsPlugin) {
    /** What a player brought to the fight, taken when they first join it. */
    class Gear(val tier: String, val armor: List<String>, val protection: Double, val weapon: String, val shield: Boolean)

    private class PlayerStats(val label: String, val gear: Gear) {
        val takenBy = HashMap<String, Double>()
        var dealt = 0.0
        var deaths = 0
        var goldenApples = 0
        var enchantedApples = 0
        var potions = 0
        var firstSeen = System.currentTimeMillis()
        var lastSeen = firstSeen
        val taken: Double get() = takenBy.values.sum()
    }

    private class Fight(
        val tag: String, val key: String, val name: String, val difficulty: String,
        val world: World, val x: Double, val z: Double, val radius: Int,
    ) {
        val startedAt: LocalDateTime = LocalDateTime.now()
        val startedMillis = System.currentTimeMillis()
        val players = ConcurrentHashMap<UUID, PlayerStats>()
        val next = AtomicInteger(1)
        @Volatile var lootTo: String? = null
    }

    private val fights = ConcurrentHashMap<String, Fight>()
    private val folder: File get() = File(plugin.dataFolder, "fights")
    private val itemKey = NamespacedKey("femitems", "item")
    private val settings: FightReportSettings get() = plugin.fightReports

    // ---------------------------------------------------------------- from the event feature

    /** [difficulty]: the event tier (easy ... boss), or for an instance run its kind (arena, dungeon, maze). */
    fun begin(tag: String, key: String, name: String, difficulty: String, world: World, x: Double, z: Double, radius: Int) {
        if (!settings.enabled) return
        fights[tag] = Fight(tag, key, name, difficulty, world, x, z, radius)
    }

    /** The event is over: write its report (only if somebody fought). [extra] goes in after `difficulty`. */
    fun finish(tag: String, outcome: String, won: Boolean, scaledFor: Int, bossHealth: Double, mobScale: Double,
               spawned: Int, left: Int, kills: Map<UUID, Int>, extra: Map<String, Any> = emptyMap()) {
        val fight = fights.remove(tag) ?: return
        if (fight.players.isEmpty()) return
        val yaml = YamlConfiguration()
        val seconds = (System.currentTimeMillis() - fight.startedMillis) / 1000
        yaml.set("event", fight.name)
        yaml.set("key", fight.key)
        yaml.set("difficulty", fight.difficulty)
        extra.forEach { (k, v) -> yaml.set(k, v) }
        yaml.set("date", fight.startedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
        yaml.set("outcome", outcome)
        yaml.set("won", won)
        yaml.set("duration-seconds", seconds)
        yaml.set("server-difficulty", fight.world.difficulty.name.lowercase())
        yaml.set("config-version", plugin.config.getInt("config-version"))
        yaml.set("femmobs-version", plugin.pluginMeta.version)
        yaml.set("scaled-for-players", scaledFor)
        yaml.set("boss-health-multiplier", round(bossHealth))
        yaml.set("mob-multiplier", round(mobScale))
        yaml.set("mobs-spawned", spawned)
        yaml.set("mobs-left", left)
        yaml.set("loot-to", fight.lootTo ?: "nobody: no boss died")
        yaml.set("players", fight.players.entries.sortedBy { it.value.label.removePrefix("Player ").toIntOrNull() ?: 0 }.map { (id, p) ->
            synchronized(p) {
                linkedMapOf<String, Any>(
                    "name" to p.label,
                    "armor-tier" to p.gear.tier,
                    "armor" to p.gear.armor,
                    "protection" to round(p.gear.protection),
                    "weapon" to p.gear.weapon,
                    "shield" to p.gear.shield,
                    "seconds-fighting" to (p.lastSeen - p.firstSeen) / 1000,
                    "hearts-taken" to round(p.taken / 2),
                    "taken-by" to p.takenBy.entries.sortedByDescending { it.value }.associate { it.key to round(it.value / 2) },
                    "hearts-dealt" to round(p.dealt / 2),
                    "kills" to (kills[id] ?: 0),
                    "deaths" to p.deaths,
                    "golden-apples" to p.goldenApples,
                    "enchanted-golden-apples" to p.enchantedApples,
                    "potions" to p.potions,
                )
            }
        })
        val name = "${fight.startedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))}_${fight.key}.yml"
        val text = yaml.saveToString()
        Bukkit.getAsyncScheduler().runNow(plugin) {
            runCatching { folder.mkdirs(); File(folder, name).writeText(text) }
                .onFailure { plugin.logger.warning("Couldn't save fight report $name: ${it.message}") }
            prune()
        }
    }

    fun shutdown() = fights.clear()

    // ---------------------------------------------------------------- from listeners

    /** Every damage event (MONITOR): players hurting event mobs, and event mobs (or their effects) hurting players. */
    fun onDamage(event: EntityDamageEvent) {
        if (fights.isEmpty()) return
        val amount = event.finalDamage.takeIf { it > 0 } ?: return
        val victim = event.entity
        val byEntity = event as? EntityDamageByEntityEvent
        val source = byEntity?.damager?.let { (it as? Projectile)?.shooter as? Entity ?: it }
        if (victim is Player) {
            if (source != null) {
                val fight = fightOf(source) ?: return
                val name = plugin.profileOf(source)?.name ?: source.type.name.lowercase().replace('_', ' ')
                record(fight, victim) { it.takenBy.merge(if (BossFeature.inAbility.get()) "$name (abilities)" else name, amount, Double::plus) }
            } else {
                // Fire, poison, wither and the like from a fight the player is already in.
                val fight = fights.values.firstOrNull { it.players.containsKey(victim.uniqueId) && near(it, victim) } ?: return
                val cause = event.cause.name.lowercase().replace('_', ' ')
                record(fight, victim) { it.takenBy.merge("effects: $cause", amount, Double::plus) }
            }
            return
        }
        val player = source as? Player ?: return
        val fight = fightOf(victim) ?: return
        val living = victim as? org.bukkit.entity.LivingEntity
        val dealt = if (living != null) minOf(amount, living.health) else amount
        record(fight, player) { it.dealt += dealt }
    }

    fun onPlayerDeath(player: Player) {
        val fight = fights.values.firstOrNull { it.players.containsKey(player.uniqueId) && near(it, player) } ?: return
        record(fight, player) { it.deaths++ }
    }

    fun onConsume(player: Player, item: ItemStack) {
        val fight = fights.values.firstOrNull { it.players.containsKey(player.uniqueId) && near(it, player) } ?: return
        record(fight, player) {
            when (item.type) {
                Material.GOLDEN_APPLE -> it.goldenApples++
                Material.ENCHANTED_GOLDEN_APPLE -> it.enchantedApples++
                Material.POTION -> it.potions++
                else -> {}
            }
        }
    }

    /** A thrown splash or lingering potion counts too. */
    fun onThrowPotion(player: Player) {
        val fight = fights.values.firstOrNull { it.players.containsKey(player.uniqueId) && near(it, player) } ?: return
        record(fight, player) { it.potions++ }
    }

    /** The boss loot rule picked [winner] for a boss of this fight. */
    fun onLoot(boss: Entity, winner: Player) {
        val fight = fightOf(boss) ?: return
        fight.lootTo = fight.players[winner.uniqueId]?.label ?: "a player who didn't fight"
    }

    /** A boss of this fight died without the loot rule handing anything out; [reason] says why. */
    fun onLootSkipped(boss: Entity, reason: String) {
        val fight = fightOf(boss) ?: return
        if (fight.lootTo == null) fight.lootTo = "nobody: $reason"
    }

    private fun fightOf(entity: Entity): Fight? {
        val tags = entity.scoreboardTags
        return fights.values.firstOrNull { it.tag in tags }
    }

    private fun near(fight: Fight, player: Player): Boolean {
        val loc = player.location
        if (loc.world != fight.world) return false
        val dx = loc.x - fight.x
        val dz = loc.z - fight.z
        val range = fight.radius + 24.0
        return dx * dx + dz * dz <= range * range
    }

    private fun record(fight: Fight, player: Player, change: (PlayerStats) -> Unit) {
        val stats = fight.players.computeIfAbsent(player.uniqueId) { PlayerStats("Player ${fight.next.getAndIncrement()}", gearOf(player)) }
        synchronized(stats) {
            change(stats)
            stats.lastSeen = System.currentTimeMillis()
        }
    }

    // ---------------------------------------------------------------- gear

    private fun gearOf(player: Player): Gear {
        val inv = player.inventory
        val pieces = listOf(inv.helmet, inv.chestplate, inv.leggings, inv.boots)
        val armor = pieces.map { item -> if (item == null || item.type.isAir) "none" else "${idOf(item)} P${item.getEnchantmentLevel(Enchantment.PROTECTION)}" }
        // The second-lowest piece: one odd helmet doesn't change the tier, two do.
        val tier = pieces.map(::tierOf).sortedBy { TIERS.indexOf(it) }[1]
        val protection = pieces.sumOf { it?.getEnchantmentLevel(Enchantment.PROTECTION) ?: 0 } / 4.0
        val hand = inv.itemInMainHand
        val weapon = if (hand.type.isAir) "none" else buildString {
            append(idOf(hand))
            listOf(Enchantment.SHARPNESS to "Sharpness", Enchantment.SMITE to "Smite", Enchantment.POWER to "Power").forEach { (enchantment, label) ->
                val level = hand.getEnchantmentLevel(enchantment)
                if (level > 0) append(" $label $level")
            }
        }
        return Gear(tier, armor, protection, weapon, inv.itemInOffHand.type == Material.SHIELD)
    }

    /** A FemItems custom item's id (custom:platinum_chestplate), or the vanilla material. Never the item's name. */
    private fun idOf(item: ItemStack): String =
        item.itemMeta?.persistentDataContainer?.get(itemKey, PersistentDataType.STRING) ?: item.type.name.lowercase()

    private fun tierOf(item: ItemStack?): String {
        if (item == null || item.type.isAir) return "none"
        val id = idOf(item)
        if ("reinforced_platinum" in id) return "reinforced platinum"
        if ("platinum" in id) return "platinum"
        return when {
            item.type.name.startsWith("NETHERITE") -> "netherite"
            item.type.name.startsWith("DIAMOND") -> "diamond"
            item.type.name.startsWith("IRON") -> "iron"
            item.type.name.startsWith("CHAINMAIL") -> "chainmail"
            item.type.name.startsWith("GOLDEN") -> "golden"
            item.type.name.startsWith("LEATHER") -> "leather"
            else -> "other"
        }
    }

    // ---------------------------------------------------------------- cleanup and summary

    /** Deletes reports older than keep-days (0 keeps them all). */
    fun prune() {
        val days = settings.keepDays
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        folder.listFiles { f -> f.isFile && f.name.endsWith(".yml") && f.lastModified() < cutoff }?.forEach { it.delete() }
    }

    /** `/femmobs fights [days]`: averages the saved reports per event and armor tier; also saved as a text file. */
    fun summary(sender: CommandSender, days: Int) {
        Bukkit.getAsyncScheduler().runNow(plugin) {
            val cutoff = System.currentTimeMillis() - days * 86_400_000L
            val reports = folder.listFiles { f -> f.isFile && f.name.endsWith(".yml") && (days <= 0 || f.lastModified() >= cutoff) }
                ?.mapNotNull { runCatching { YamlConfiguration.loadConfiguration(it) }.getOrNull() } ?: emptyList()
            val lines = summarize(reports, days)
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
            val file = File(File(plugin.dataFolder, "fights-summaries"), "${stamp}_last-${if (days <= 0) "all" else "$days"}-days.txt")
            runCatching { file.parentFile.mkdirs(); file.writeText(lines.joinToString(System.lineSeparator())) }
            val saved = "Saved to plugins/FemMobs/fights-summaries/${file.name}"
            if (sender is Player) sender.scheduler.run(plugin, { lines.forEach { sender.sendMessage(Msg.detail(it)) }; sender.sendMessage(Msg.detail(saved)) }, null)
            else { lines.forEach { plugin.logger.info(it) }; plugin.logger.info(saved) }
        }
    }

    private fun summarize(reports: List<YamlConfiguration>, days: Int): List<String> {
        val out = mutableListOf("Real fights${if (days > 0) " in the last $days days" else ""}: ${reports.size} report(s). Hearts are what each player took (to heal back).")
        if (reports.isEmpty()) return out
        val byEvent = reports.groupBy { it.getString("key") ?: "?" }
        // Events by tier, then instance runs by kind.
        val order = Difficulty.entries.map { it.name.lowercase() } + listOf("arena", "dungeon", "maze")
        for ((_, group) in byEvent.entries.sortedWith(compareBy({ order.indexOf(it.value.first().getString("difficulty")) }, { it.key }))) {
            val first = group.first()
            val wins = group.count { it.getBoolean("won") }
            val players = group.map { it.getMapList("players").size }
            out += ""
            out += "${first.getString("event")} (${first.getString("difficulty")}): ${group.size} fight(s), won ${pct(wins, group.size)}, " +
                "about ${group.map { it.getLong("duration-seconds") }.average().toLong()}s, ${fmt(players.average())} players on average"
            // Per armor tier and group size: one player alone plays a different fight than four together.
            val rows = group.flatMap { report ->
                val size = report.getMapList("players").size
                report.getMapList("players").map { Triple(it["armor-tier"]?.toString() ?: "?", size, it) }
            }.groupBy { it.first to it.second }
            for ((key, entries) in rows.entries.sortedWith(compareBy({ TIERS.indexOf(it.key.first) }, { it.key.second }))) {
                val stats = entries.map { it.third }
                fun avg(field: String) = stats.map { (it[field] as? Number)?.toDouble() ?: 0.0 }.average()
                val deaths = stats.sumOf { (it["deaths"] as? Number)?.toInt() ?: 0 }
                val shields = stats.count { it["shield"] == true }
                out += "  ${key.first}, ${if (key.second == 1) "solo" else "${key.second} players"}: ${stats.size} player-fight(s), " +
                    "${fmt(avg("hearts-taken"))} hearts taken, ${fmt(avg("hearts-dealt"))} dealt, $deaths death(s), " +
                    "${fmt(avg("golden-apples") + avg("enchanted-golden-apples"))} golden apples and ${fmt(avg("potions"))} potions each, " +
                    "shield ${pct(shields, stats.size)}"
            }
        }
        return out
    }

    private fun pct(part: Int, whole: Int) = if (whole == 0) "0%" else "${part * 100 / whole}%"
    private fun fmt(value: Double) = "%.1f".format(java.util.Locale.ROOT, value)
    private fun round(value: Double) = Math.round(value * 10) / 10.0

    companion object {
        val TIERS = listOf("none", "other", "leather", "golden", "chainmail", "iron", "diamond", "netherite", "platinum", "reinforced platinum", "?")
    }
}
