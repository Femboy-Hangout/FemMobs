package dev.femmobs

import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

enum class LootMode { TOP_DAMAGE, LAST_HIT, EVERYONE }

class BossLootSettings(val mode: LootMode, val freeAfterSeconds: Int)

fun loadBossLoot(section: ConfigurationSection?): BossLootSettings {
    val raw = section?.getString("mode", "top-damage") ?: "top-damage"
    val mode = LootMode.entries.firstOrNull { it.name.equals(raw.replace('-', '_'), true) }
        ?: throw IllegalArgumentException("boss-loot.mode must be top-damage, last-hit or everyone (got '$raw')")
    return BossLootSettings(mode, (section?.getInt("free-after-seconds", 60) ?: 60).coerceIn(0, 600))
}

/**
 * A boss's custom drops (FemItems items: its weapon, gear, platinum) go to one player: by default the one who dealt
 * the most damage, so nobody can steal the loot with the last hit. They go straight into that player's inventory,
 * so nothing valuable lies on the ground for hoppers or other players. Whatever doesn't fit drops at the player's
 * feet, and only they can pick it up until [BossLootSettings.freeAfterSeconds] have passed. Normal drops (rotten
 * flesh, bones, ...) and XP orbs drop as usual for anyone. Applies to bosses (profiles with `boss:`) and to the boss
 * of an event (such as the Dreadbound).
 */
class BossLootFeature(private val plugin: FemMobsPlugin) {
    /** Boss to (player to damage dealt). Only bosses that a player hurt are here. */
    private val damage = ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, Double>>()
    private val mini = MiniMessage.miniMessage()

    private val settings: BossLootSettings get() = plugin.bossLoot
    /** FemItems marks every custom item with this key (its item id). */
    private val customKey = NamespacedKey("femitems", "item")

    private fun isCustom(stack: ItemStack) = stack.hasItemMeta() && stack.persistentDataContainer.has(customKey)

    /** MONITOR: the damage that actually landed, after armor and group scaling, and no more than the health left. */
    fun onDamage(event: EntityDamageByEntityEvent) {
        val boss = event.entity as? LivingEntity ?: return
        if (!plugin.isLootBoss(boss)) return
        val player = event.damager as? Player ?: (event.damager as? Projectile)?.shooter as? Player ?: return
        val dealt = minOf(event.finalDamage, boss.health)
        if (dealt <= 0) return
        damage.computeIfAbsent(boss.uniqueId) { ConcurrentHashMap() }.merge(player.uniqueId, dealt, Double::plus)
    }

    fun onGone(entity: Entity) { damage.remove(entity.uniqueId) }

    /** HIGHEST, after every plugin added its drops. Returns true when it took the boss's custom drops. */
    fun onDeathDrops(death: EntityDeathEvent): Boolean {
        val boss = death.entity
        val dealt = damage.remove(boss.uniqueId) ?: return false
        val s = settings
        if (s.mode == LootMode.EVERYONE || death.drops.none(::isCustom)) return false
        val total = dealt.values.sum().coerceAtLeast(0.001)
        // Best first; a player who left or is dead or far away passes the loot to the next one.
        val ranked = when (s.mode) {
            LootMode.LAST_HIT -> listOfNotNull(boss.killer?.uniqueId) + dealt.entries.sortedByDescending { it.value }.map { it.key }
            else -> dealt.entries.sortedByDescending { it.value }.map { it.key }
        }.distinct()
        val winner = ranked.mapNotNull(Bukkit::getPlayer).firstOrNull { player ->
            player.isValid && !player.isDead && player.world == boss.world && player.gameMode != GameMode.SPECTATOR &&
                player.location.distanceSquared(boss.location) < LOOT_RANGE * LOOT_RANGE
        } ?: return false
        // Only the custom items; the normal drops stay in the event and fall on the ground as usual.
        val drops = death.drops.filter(::isCustom).map { it.clone() }
        death.drops.removeIf(::isCustom)
        val name = plugin.profileOf(boss)?.name ?: boss.name
        val spot = boss.location
        // The winner may be on another region thread (Folia): hand the items over on theirs.
        val handed = winner.scheduler.run(plugin, { give(winner, drops, name, s) }, { dropFree(spot, drops) })
        if (handed == null) dropFree(spot, drops)
        plugin.fights.onLoot(boss, winner)
        announce(name, winner, (dealt[winner.uniqueId] ?: 0.0) / total, dealt.keys, s)
        return true
    }

    /** Into the winner's inventory; what doesn't fit drops at their feet, theirs alone for a while. Winner's thread. */
    private fun give(winner: Player, drops: List<ItemStack>, mob: String, s: BossLootSettings) {
        val left = winner.inventory.addItem(*drops.map { it.clone() }.toTypedArray()).values
        left.forEach { stack ->
            winner.world.dropItem(winner.location, stack) { item ->
                item.owner = winner.uniqueId
                item.isGlowing = true
                item.addScoreboardTag(LOOT_TAG)
                if (s.freeAfterSeconds > 0) item.scheduler.runDelayed(plugin, { item.owner = null; item.isGlowing = false },
                    null, s.freeAfterSeconds * 20L)
            }
        }
        val template = if (left.isEmpty()) plugin.chat.bossLootReceived else plugin.chat.bossLootFull
        if (template.isBlank()) return
        winner.sendMessage(mini.deserialize(Msg.prefix + template, TagResolver.resolver(
            Placeholder.unparsed("mob", mob),
            Placeholder.unparsed("count", left.sumOf { it.amount }.toString()),
            Placeholder.unparsed("seconds", s.freeAfterSeconds.toString()),
        )))
    }

    /** The winner logged off before the hand-over: the loot drops where the boss died, like vanilla. */
    private fun dropFree(spot: Location, drops: List<ItemStack>) {
        Bukkit.getRegionScheduler().execute(plugin, spot) { drops.forEach { spot.world.dropItemNaturally(spot, it) } }
    }

    private fun announce(name: String, winner: Player, share: Double, damagers: Set<UUID>, s: BossLootSettings) {
        val template = plugin.chat.bossLoot
        // Fighting alone, the loot is obviously yours.
        if (template.isBlank() || damagers.size < 2) return
        val line = mini.deserialize(Msg.prefix + template, TagResolver.resolver(
            Placeholder.unparsed("player", winner.name),
            Placeholder.unparsed("mob", name),
            Placeholder.unparsed("percent", (share * 100).roundToInt().toString()),
            Placeholder.unparsed("reason", if (s.mode == LootMode.LAST_HIT) "landed the final blow" else "dealt the most damage"),
        ))
        damagers.mapNotNull(Bukkit::getPlayer).forEach { player -> player.scheduler.run(plugin, { player.sendMessage(line) }, null) }
    }

    companion object {
        const val LOOT_TAG = "femmobs.boss_loot"
        /** The winner has to be around: somebody who logged off or walked away passes it on. */
        private const val LOOT_RANGE = 96.0
    }
}
