package dev.femmobs

import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDeathEvent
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
 * Boss drops (vanilla and other plugins' loot, such as FemItems) go to one player: by default the one who dealt the
 * most damage, so nobody can steal the loot with the last hit. The drops land where the boss died and only that
 * player can pick them up, until [BossLootSettings.freeAfterSeconds] have passed. XP orbs stay free for anyone.
 * Applies to bosses (profiles with `boss:`) and to the boss of an event (such as the Dreadbound).
 */
class BossLootFeature(private val plugin: FemMobsPlugin) {
    /** Boss to (player to damage dealt). Only bosses that a player hurt are here. */
    private val damage = ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, Double>>()
    private val mini = MiniMessage.miniMessage()

    private val settings: BossLootSettings get() = plugin.bossLoot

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

    /** HIGHEST, after every plugin added its drops. Returns true when it took the boss's drops. */
    fun onDeathDrops(death: EntityDeathEvent): Boolean {
        val boss = death.entity
        val dealt = damage.remove(boss.uniqueId) ?: return false
        val s = settings
        if (s.mode == LootMode.EVERYONE || death.drops.isEmpty()) return false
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
        val drops = death.drops.toList()
        death.drops.clear()
        drops.forEach { stack ->
            boss.world.dropItemNaturally(boss.location, stack) { item ->
                item.owner = winner.uniqueId
                item.isGlowing = true
                item.addScoreboardTag(LOOT_TAG)
                if (s.freeAfterSeconds > 0) item.scheduler.runDelayed(plugin, { item.owner = null; item.isGlowing = false },
                    null, s.freeAfterSeconds * 20L)
            }
        }
        plugin.fights.onLoot(boss, winner)
        announce(boss, winner, (dealt[winner.uniqueId] ?: 0.0) / total, dealt.keys, s)
        return true
    }

    private fun announce(boss: LivingEntity, winner: Player, share: Double, damagers: Set<UUID>, s: BossLootSettings) {
        val template = plugin.chat.bossLoot
        // Fighting alone, the loot is obviously yours.
        if (template.isBlank() || damagers.size < 2) return
        val name = plugin.profileOf(boss)?.name ?: boss.name
        val line = mini.deserialize(Msg.prefix + template, TagResolver.resolver(
            Placeholder.unparsed("player", winner.name),
            Placeholder.unparsed("mob", name),
            Placeholder.unparsed("percent", (share * 100).roundToInt().toString()),
            Placeholder.unparsed("reason", if (s.mode == LootMode.LAST_HIT) "landed the final blow" else "dealt the most damage"),
            Placeholder.unparsed("seconds", s.freeAfterSeconds.toString()),
        ))
        damagers.mapNotNull(Bukkit::getPlayer).forEach { player -> player.scheduler.run(plugin, { player.sendMessage(line) }, null) }
    }

    companion object {
        const val LOOT_TAG = "femmobs.boss_loot"
        /** The winner has to be around: somebody who logged off or walked away passes it on. */
        private const val LOOT_RANGE = 96.0
    }
}
