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
import org.bukkit.persistence.PersistentDataType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

enum class LootMode { TOP_DAMAGE, LAST_HIT, EVERYONE }

class BossLootSettings(
    val mode: LootMode,
    val freeAfterSeconds: Int,
    /** FemItems item ids (e.g. platinum_nugget) that every helper gets a copy of, not only the winner. */
    val sharedItems: Set<String> = emptySet(),
    /** Share of the boss's damage (0 to 1) a player needs to get the shared items. */
    val sharedMinDamage: Double = 0.1,
    /** The shared items' pot grows by this much per helper (0.25 = +25% each); it's split by damage share. */
    val sharedHelperBonus: Double = 0.25,
    /** No placing blocks or emptying buckets this close to a living boss (0 = allowed). */
    val noBuildingRadius: Int = 32,
)

fun loadBossLoot(section: ConfigurationSection?): BossLootSettings {
    val raw = section?.getString("mode", "top-damage") ?: "top-damage"
    val mode = LootMode.entries.firstOrNull { it.name.equals(raw.replace('-', '_'), true) }
        ?: throw IllegalArgumentException("boss-loot.mode must be top-damage, last-hit or everyone (got '$raw')")
    return BossLootSettings(
        mode,
        (section?.getInt("free-after-seconds", 60) ?: 60).coerceIn(0, 600),
        sharedItems = (section?.getStringList("shared-items") ?: emptyList()).map { it.trim().lowercase().removePrefix("custom:") }.filter { it.isNotEmpty() }.toSet(),
        sharedMinDamage = ((section?.getDouble("shared-min-damage", 10.0) ?: 10.0) / 100.0).coerceIn(0.0, 1.0),
        sharedHelperBonus = ((section?.getDouble("shared-helper-bonus", 25.0) ?: 25.0) / 100.0).coerceIn(0.0, 2.0),
        noBuildingRadius = (section?.getInt("no-building-radius", 32) ?: 32).coerceIn(0, 128),
    )
}

/**
 * Splits [total] of a shared item between the [eligible] players (id to damage dealt) by their share of the damage:
 * everyone gets at least 1, and what rounding leaves over goes to the [winner] (who never ends up below 1).
 */
fun splitShared(total: Int, eligible: Map<UUID, Double>, winner: UUID): Map<UUID, Int> {
    if (eligible.isEmpty()) return emptyMap()
    val sum = eligible.values.sum().coerceAtLeast(0.001)
    val shares = eligible.mapValuesTo(LinkedHashMap()) { (_, dealt) -> maxOf(1, kotlin.math.floor(total * dealt / sum).toInt()) }
    shares[winner] = maxOf(1, (shares[winner] ?: 0) + total - shares.values.sum())
    return shares
}

/** The shared items' pot: what the boss dropped, plus [bonus] (0.25 = 25%) of it for each helper besides the winner. */
fun sharedPot(dropped: Int, helpers: Int, bonus: Double): Int = kotlin.math.round(dropped * (1 + bonus * helpers)).toInt().coerceAtLeast(dropped)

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

    /** A FemItems item listed in `shared-items` (ids are compared without a `custom:` prefix). */
    private fun isShared(stack: ItemStack, s: BossLootSettings): Boolean {
        if (s.sharedItems.isEmpty() || !stack.hasItemMeta()) return false
        val id = stack.persistentDataContainer.get(customKey, PersistentDataType.STRING)?.lowercase() ?: return false
        return id.substringAfterLast(':') in s.sharedItems || id in s.sharedItems
    }

    /** MONITOR: the damage that actually landed, after armor and group scaling, and no more than the health left. */
    fun onDamage(event: EntityDamageByEntityEvent) {
        val boss = event.entity as? LivingEntity ?: return
        if (!plugin.isLootBoss(boss)) return
        val player = event.damager as? Player ?: (event.damager as? Projectile)?.shooter as? Player ?: return
        val dealt = minOf(event.finalDamage, boss.health)
        if (dealt <= 0) return
        damage.computeIfAbsent(boss.uniqueId) { ConcurrentHashMap() }.merge(player.uniqueId, dealt, Double::plus)
        if (event.finalDamage >= boss.health) markWinner(boss)
    }

    /**
     * MONITOR, any damage: the killing blow marks the winner before the death event, so it's on the boss before any
     * plugin's death listener runs (FemItems' trophies), whatever their order. Fire, falls and the like count too.
     */
    fun onLethal(event: org.bukkit.event.entity.EntityDamageEvent) {
        if (event is EntityDamageByEntityEvent) return // onDamage marks those, after counting the hit
        val boss = event.entity as? LivingEntity ?: return
        if (event.finalDamage >= boss.health) markWinner(boss)
    }

    fun onGone(entity: Entity) { damage.remove(entity.uniqueId) }

    private fun isAround(player: Player, boss: Entity) = player.isValid && !player.isDead && player.world == boss.world &&
        player.gameMode != GameMode.SPECTATOR && player.location.distanceSquared(boss.location) < LOOT_RANGE * LOOT_RANGE

    /** Who gets the loot: best first; a player who left or is dead or far away passes it to the next one. */
    private fun winnerOf(boss: LivingEntity, dealt: Map<UUID, Double>, s: BossLootSettings): Player? {
        val ranked = when (s.mode) {
            LootMode.LAST_HIT -> listOfNotNull(boss.killer?.uniqueId) + dealt.entries.sortedByDescending { it.value }.map { it.key }
            else -> dealt.entries.sortedByDescending { it.value }.map { it.key }
        }.distinct()
        return ranked.mapNotNull(Bukkit::getPlayer).firstOrNull { isAround(it, boss) }
    }

    /**
     * LOWEST, before other plugins roll drops: puts the winner's UUID on the boss (`femmobs:loot_winner`), so
     * FemItems knows who gets the loot (first-kill trophies). Nothing for `mode: everyone` or a boss no player hurt.
     */
    fun markWinner(boss: LivingEntity) {
        if (!plugin.isLootBoss(boss)) return
        val s = settings
        if (s.mode == LootMode.EVERYONE) return
        val dealt = damage[boss.uniqueId] ?: return
        val winner = winnerOf(boss, dealt, s) ?: return
        boss.persistentDataContainer.set(winnerKey, PersistentDataType.STRING, winner.uniqueId.toString())
    }

    private val winnerKey = NamespacedKey("femmobs", "loot_winner")

    /** Bosses whose loot the LOW pass already handed out (the HIGHEST pass then only takes what was added later). */
    private val handedOut: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /**
     * Takes the boss's custom drops and hands them out. Runs twice: at LOW ([final] false), right after FemItems
     * (LOWEST) rolled them and before item-grabbing enchants such as Telekinesis (which would give everything to the
     * last hit); and at HIGHEST ([final] true) for custom drops another plugin added later, and to log a boss that
     * gave nothing. Returns true when it took custom drops.
     */
    fun onDeathDrops(death: EntityDeathEvent, final: Boolean): Boolean {
        val boss = death.entity
        val tracked = if (final) damage.remove(boss.uniqueId) else damage[boss.uniqueId]
        val already = if (final) handedOut.remove(boss.uniqueId) else false
        if (!plugin.isLootBoss(boss) && tracked == null) return false
        val bossName = plugin.profileOf(boss)?.name ?: boss.name
        val custom = death.drops.filter(::isCustom).joinToString(", ") { "${it.amount}x ${plainName(it)}" }
        val s = settings
        // Every boss death says what happened to its loot, in the log and in the fight report (once).
        fun skip(reason: String): Boolean {
            if (!final || already) return false
            plugin.logger.info("Boss loot: $bossName -> $reason")
            plugin.fights.onLootSkipped(boss, reason)
            return false
        }
        if (custom.isEmpty()) return skip("no custom drops")
        if (tracked == null) return skip("no player damage recorded, dropped on the ground ($custom)")
        if (s.mode == LootMode.EVERYONE) return skip("mode everyone, dropped on the ground ($custom)")
        val dealt = tracked
        val total = dealt.values.sum().coerceAtLeast(0.001)
        fun around(player: Player) = isAround(player, boss)
        val winner = winnerOf(boss, dealt, s)
            ?: return skip("no damager online and within ${LOOT_RANGE.toInt()} blocks, dropped on the ground ($custom)")
        // Only the custom items; the normal drops stay in the event and fall on the ground as usual.
        val drops = death.drops.filter(::isCustom).map { it.clone() }
        death.drops.removeIf(::isCustom)
        val name = plugin.profileOf(boss)?.name ?: boss.name
        val spot = boss.location
        // Shared items (platinum): everyone who did at least shared-min-damage of the damage gets a cut of one pot,
        // by their share of the damage. The pot grows by shared-helper-bonus per helper, so a group isn't paid less
        // than a solo kill. The winner always counts, even when the others did most of the damage between them.
        val shared = drops.filter { isShared(it, s) }
        val helpers = if (shared.isEmpty()) emptyList() else dealt.filter { (id, amount) -> id != winner.uniqueId && amount / total >= s.sharedMinDamage }
            .keys.mapNotNull(Bukkit::getPlayer).filter(::around)
        val eligible = buildMap {
            put(winner.uniqueId, dealt[winner.uniqueId] ?: 0.0)
            helpers.forEach { put(it.uniqueId, dealt[it.uniqueId] ?: 0.0) }
        }
        val cuts = shared.map { stack -> stack to splitShared(sharedPot(stack.amount, helpers.size, s.sharedHelperBonus), eligible, winner.uniqueId) }
        val winnerDrops = drops.filterNot { isShared(it, s) } + cuts.mapNotNull { (stack, split) ->
            split[winner.uniqueId]?.let { amount -> stack.clone().apply { this.amount = amount } }
        }
        // The winner may be on another region thread (Folia): hand the items over on theirs.
        val handed = winner.scheduler.run(plugin, { give(winner, winnerDrops, name, s) }, { dropFree(spot, winnerDrops) })
        if (handed == null) dropFree(spot, winnerDrops)
        helpers.forEach { helper ->
            val copy = cuts.mapNotNull { (stack, split) -> split[helper.uniqueId]?.let { amount -> stack.clone().apply { this.amount = amount } } }
            if (copy.isEmpty()) return@forEach
            if (helper.scheduler.run(plugin, { give(helper, copy, name, s, share = true) }, null) == null) dropFree(spot, copy)
        }
        if (!final) handedOut.add(boss.uniqueId)
        if (!already) plugin.fights.onLoot(boss, winner)
        plugin.logger.info("Boss loot: $bossName -> ${winner.name} ($custom)" +
            if (helpers.isEmpty()) "" else ", shared by damage: " + cuts.joinToString("; ") { (stack, split) ->
                plainName(stack) + " " + split.entries.joinToString(", ") { (id, amount) -> "${Bukkit.getPlayer(id)?.name ?: "?"} $amount" }
            })
        if (!already) announce(name, winner, (dealt[winner.uniqueId] ?: 0.0) / total, dealt.keys, s)
        return true
    }

    /** Into the winner's inventory; what doesn't fit drops at their feet, theirs alone for a while. Winner's thread. */
    private fun give(winner: Player, drops: List<ItemStack>, mob: String, s: BossLootSettings, share: Boolean = false) {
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
        val template = if (left.isNotEmpty()) plugin.chat.bossLootFull else if (share) plugin.chat.bossLootShared else plugin.chat.bossLootReceived
        if (template.isBlank()) return
        winner.sendMessage(mini.deserialize(Msg.prefix + template, TagResolver.resolver(
            Placeholder.unparsed("mob", mob),
            Placeholder.unparsed("count", left.sumOf { it.amount }.toString()),
            Placeholder.unparsed("seconds", s.freeAfterSeconds.toString()),
            Placeholder.unparsed("items", drops.joinToString(", ") { t("units.item", "amount" to it.amount, "item" to plainName(it)) }),
        )))
    }

    private fun plainName(stack: ItemStack): String =
        stack.itemMeta?.displayName()?.let { net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(it) }
            ?: stack.type.name.lowercase().replace('_', ' ')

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
            Placeholder.unparsed("reason", t(if (s.mode == LootMode.LAST_HIT) "boss-loot-reason-last-hit" else "boss-loot-reason-damage")),
        ))
        damagers.mapNotNull(Bukkit::getPlayer).forEach { player -> player.scheduler.run(plugin, { player.sendMessage(line) }, null) }
    }

    companion object {
        const val LOOT_TAG = "femmobs.boss_loot"
        /** The winner has to be around: somebody who logged off or walked away passes it on. */
        private val LOOT_RANGE: Double get() = Tuning.current.bossLootRange
    }
}
