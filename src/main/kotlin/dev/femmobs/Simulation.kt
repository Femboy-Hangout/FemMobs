package dev.femmobs

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.command.CommandSender
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mob
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.entity.Vindicator
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.potion.PotionEffectType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Balance testing: `/femmobs simulate <boss> <sharpness|smite>` builds a small walled arena and has a boss fight
 * a "test knight", a mob in Protection IV netherite whose hits count as a player with a maxed netherite sword
 * (a full-charge swing every 0.625 s, half of them crits, Smite resistance included). The knight has 1024 health
 * so the whole fight plays out; the report says how many hearts a player would have lost, to what, how often the
 * knight could actually hit, and how long the boss lasted. Bosses treat knights like players, abilities included.
 */
class SimulationFeature(private val plugin: FemMobsPlugin) : Listener {
    /** What the test knight wears and wields. [sword] is the sword's attack damage, [bonus] its enchantment's. */
    enum class Weapon(
        val label: String, val sword: Double, val bonus: Double, val swordItem: Material, val enchantment: Enchantment, val level: Int,
        val armor: String, val protection: Int,
    ) {
        SHARPNESS("maxed netherite, Sharpness V", 8.0, 3.0, Material.NETHERITE_SWORD, Enchantment.SHARPNESS, 5, "NETHERITE", 4),
        SMITE("maxed netherite, Smite V", 8.0, 12.5, Material.NETHERITE_SWORD, Enchantment.SMITE, 5, "NETHERITE", 4),
        /** A mid-game player: full iron with Protection II, iron sword with Sharpness III. */
        IRON("iron Protection II, Sharpness III iron sword", 6.0, 2.0, Material.IRON_SWORD, Enchantment.SHARPNESS, 3, "IRON", 2),
    }

    private inner class Duel(val profile: MobProfile, val weapon: Weapon, val boss: LivingEntity, val knight: LivingEntity, val origin: Location) {
        val startedAt = System.currentTimeMillis()
        val taken = ConcurrentHashMap<String, Double>()
        val abilities = ConcurrentHashMap<String, AtomicInteger>()
        var knightHits = 0
        var dealt = 0.0
        @Volatile var finished = false
        val seconds: Long get() = (System.currentTimeMillis() - startedAt) / 1000
    }

    private val duels = ConcurrentHashMap<UUID, Duel>()
    private val byKnight = ConcurrentHashMap<UUID, Duel>()

    // ---------------------------------------------------------------- commands

    private val bossSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        (bossKeys() + "all").filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }
    private val weaponSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        listOf("sharpness", "smite", "iron", "both", "all").filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    private fun bossKeys(): List<String> = plugin.allProfiles().filter { it.boss != null || it.smiteResistance > 0 }.map { it.key }

    fun command(): LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("simulate")
        .then(Commands.argument("boss", StringArgumentType.word()).suggests(bossSuggestions)
            .then(Commands.argument("kit", StringArgumentType.word()).suggests(weaponSuggestions)
                .executes { ctx ->
                    val sender = ctx.source.sender
                    if (sender !is Player) { sender.say("From the console, add coordinates: /femmobs simulate <boss> <kit> <x> <y> <z>"); return@executes 0 }
                    sender.scheduler.run(plugin, { start(sender, sender.location.clone().add(sender.location.direction.setY(0).normalize().multiply(16.0)),
                        StringArgumentType.getString(ctx, "boss"), StringArgumentType.getString(ctx, "kit")) }, null)
                    1
                }
                .then(Commands.argument("x", IntegerArgumentType.integer()).then(Commands.argument("y", IntegerArgumentType.integer())
                    .then(Commands.argument("z", IntegerArgumentType.integer()).executes { ctx ->
                        val sender = ctx.source.sender
                        val world = (sender as? Player)?.world ?: Bukkit.getWorlds().first()
                        start(sender, Location(world, IntegerArgumentType.getInteger(ctx, "x").toDouble(), IntegerArgumentType.getInteger(ctx, "y").toDouble(),
                            IntegerArgumentType.getInteger(ctx, "z").toDouble()), StringArgumentType.getString(ctx, "boss"), StringArgumentType.getString(ctx, "kit"))
                        1
                    })))))

    private fun start(sender: CommandSender, at: Location, bossArg: String, weaponArg: String) {
        val keys = if (bossArg.equals("all", true)) bossKeys() else listOfNotNull(bossKeys().firstOrNull { it.equals(bossArg, true) })
        if (keys.isEmpty()) { plugin.tell(sender, "Unknown boss '$bossArg'. Bosses: ${bossKeys().joinToString(", ")}, or all."); return }
        val weapons = when (weaponArg.lowercase()) {
            "sharpness" -> listOf(Weapon.SHARPNESS)
            "smite" -> listOf(Weapon.SMITE)
            "iron" -> listOf(Weapon.IRON)
            "both" -> listOf(Weapon.SHARPNESS, Weapon.SMITE)
            "all" -> Weapon.entries.toList()
            else -> { plugin.tell(sender, "Kit must be sharpness, smite, iron, both (sharpness and smite) or all."); return }
        }
        var index = 0
        for (key in keys) for (weapon in weapons) {
            // One arena per fight, 48 blocks apart along X.
            val origin = Location(at.world, at.blockX + index * 48.0 + 0.5, at.blockY.toDouble(), at.blockZ + 0.5)
            index++
            launch(origin, plugin.profileFor(key)!!, weapon)
        }
        plugin.tell(sender, "Started $index simulated fight(s). Results go to the server log (and to you), each when its boss dies or after 5 minutes.")
        reportTo = sender
    }

    @Volatile private var reportTo: CommandSender? = null

    private fun launch(origin: Location, profile: MobProfile, weapon: Weapon) {
        val world = origin.world
        val chunks = (-1..1).flatMap { dx -> (-1..1).map { dz -> (origin.blockX shr 4) + dx to (origin.blockZ shr 4) + dz } }
        val futures = chunks.map { (cx, cz) -> world.getChunkAtAsync(cx, cz) }
        java.util.concurrent.CompletableFuture.allOf(*futures.toTypedArray()).whenComplete { _, _ ->
            Bukkit.getRegionScheduler().execute(plugin, origin) {
                // Vanilla stops running mobs in a world with no players unless chunks are force-loaded.
                chunks.forEach { (cx, cz) -> world.getChunkAt(cx, cz).isForceLoaded = true }
                buildArena(world, origin)
                val boss = plugin.spawnProfile(profile, origin.clone().add(5.0, 0.0, 0.0)) { it.addScoreboardTag(TAG) }
                val knight = world.spawn(origin.clone().add(-5.0, 0.0, 0.0), Vindicator::class.java) { dressKnight(it, weapon) }
                val duel = Duel(profile, weapon, boss, knight, origin)
                duels[boss.uniqueId] = duel
                byKnight[knight.uniqueId] = duel
                boss.scheduler.runAtFixedRate(plugin, { task -> if (!watch(duel)) task.cancel() }, { finish(duel, "boss unloaded") }, 20L, 20L)
            }
        }
    }

    /** A 21x21 floor with 6-high walls and a clear inside. */
    private fun buildArena(world: World, origin: Location) {
        val y = origin.blockY
        for (x in -10..10) for (z in -10..10) {
            val wall = x == -10 || x == 10 || z == -10 || z == 10
            world.getBlockAt(origin.blockX + x, y - 1, origin.blockZ + z).type = Material.SMOOTH_STONE
            for (dy in 0..6) world.getBlockAt(origin.blockX + x, y + dy, origin.blockZ + z).type = if (wall && dy < 6) Material.BARRIER else Material.AIR
        }
    }

    private fun dressKnight(knight: Vindicator, weapon: Weapon) {
        knight.addScoreboardTag(DUMMY_TAG)
        knight.customName(Component.text("Test Knight (${weapon.label})", NamedTextColor.AQUA))
        knight.isCustomNameVisible = true
        knight.isPersistent = true
        knight.removeWhenFarAway = false
        knight.setCanJoinRaid(false)
        knight.isPatrolLeader = false
        knight.getAttribute(Attribute.MAX_HEALTH)?.baseValue = 1024.0
        knight.health = 1024.0
        val equipment = knight.equipment
        fun item(material: Material, enchantment: Enchantment, level: Int) = ItemStack(material).also { it.addUnsafeEnchantment(enchantment, level) }
        fun armor(piece: String) = item(Material.valueOf("${weapon.armor}_$piece"), Enchantment.PROTECTION, weapon.protection)
        equipment.setItem(EquipmentSlot.HEAD, armor("HELMET"))
        equipment.setItem(EquipmentSlot.CHEST, armor("CHESTPLATE"))
        equipment.setItem(EquipmentSlot.LEGS, armor("LEGGINGS"))
        equipment.setItem(EquipmentSlot.FEET, armor("BOOTS"))
        equipment.setItem(EquipmentSlot.HAND, item(weapon.swordItem, weapon.enchantment, weapon.level))
        EquipmentSlot.entries.filter { it != EquipmentSlot.BODY && it != EquipmentSlot.SADDLE }.forEach { runCatching { equipment.setDropChance(it, 0f) } }
    }

    /** Every second on the boss's thread: keep the two on each other, end the fight when it's decided. */
    private fun watch(duel: Duel): Boolean {
        if (duel.finished) return false
        if (!duel.boss.isValid || duel.boss.isDead) { finish(duel, "boss killed"); return false }
        if (!duel.knight.isValid || duel.knight.isDead) { finish(duel, "knight died"); return false }
        if (duel.seconds >= TIMEOUT_SECONDS) { finish(duel, "time limit"); return false }
        (duel.boss as? Mob)?.let { if (it.target != duel.knight) it.target = duel.knight }
        (duel.knight as? Mob)?.let { if (it.target != duel.boss) it.target = duel.boss }
        return true
    }

    // ---------------------------------------------------------------- damage

    /** The knight's swing becomes what a player would deal in that time: 1.6 full-charge swings, half crits. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onKnightHit(event: EntityDamageByEntityEvent) {
        val duel = byKnight[event.damager.uniqueId] ?: return
        event.isCancelled = true
        if (event.entity != duel.boss) return
        val boss = duel.boss
        val weakness = duel.knight.getPotionEffect(PotionEffectType.WEAKNESS)?.let { 4.0 * (it.amplifier + 1) } ?: 0.0
        val sword = max(0.0, duel.weapon.sword - weakness)
        fun hit(raw: Double): Double {
            var d = raw
            if (duel.weapon == Weapon.SMITE && duel.profile.smiteResistance > 0) {
                val full = duel.weapon.sword + duel.weapon.bonus
                d *= (full - duel.weapon.bonus * duel.profile.smiteResistance) / full
            }
            val armor = boss.getAttribute(Attribute.ARMOR)?.value ?: 0.0
            val toughness = boss.getAttribute(Attribute.ARMOR_TOUGHNESS)?.value ?: 0.0
            val f = 2 + toughness / 4
            val g = min(max(armor - d / f, armor * 0.2), 20.0)
            d *= 1 - g / 25
            val epf = listOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)
                .sumOf { boss.equipment?.getItem(it)?.getEnchantmentLevel(Enchantment.PROTECTION) ?: 0 }
            d *= 1 - min(epf, 20) / 25.0
            boss.getPotionEffect(PotionEffectType.RESISTANCE)?.let { d *= max(0.0, 1 - 0.2 * (it.amplifier + 1)) }
            return d
        }
        val damage = SWINGS_PER_SECOND * (0.5 * hit(sword + duel.weapon.bonus) + 0.5 * hit(sword * 1.5 + duel.weapon.bonus))
        duel.knightHits++
        duel.dealt += damage
        boss.noDamageTicks = 0
        if (boss.health - damage <= 0) boss.health = 0.0 else boss.health = boss.health - damage
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onKnightHurt(event: EntityDamageEvent) {
        val duel = byKnight[event.entity.uniqueId] ?: return
        val damager = (event as? EntityDamageByEntityEvent)?.damager
        val source = (damager as? Projectile)?.shooter as? Entity ?: damager
        val kind = when {
            source == duel.boss && damager is Projectile -> "fireballs/arrows"
            source == duel.boss && BossFeature.inAbility.get() -> "abilities"
            source == duel.boss -> "melee"
            source != null && BossFeature.MINION_TAG in source.scoreboardTags -> "summoned minions"
            else -> event.cause.name.lowercase().replace('_', ' ')
        }
        duel.taken.merge(kind, event.finalDamage, Double::plus)
    }

    fun onAbility(boss: Entity, type: AbilityType) {
        duels[boss.uniqueId]?.abilities?.computeIfAbsent(type.name.lowercase()) { AtomicInteger() }?.incrementAndGet()
    }

    // ---------------------------------------------------------------- results

    private fun finish(duel: Duel, why: String) {
        if (duel.finished) return
        duel.finished = true
        duels.remove(duel.boss.uniqueId)
        byKnight.remove(duel.knight.uniqueId)
        val seconds = duel.seconds.coerceAtLeast(1)
        val max = duel.boss.getAttribute(Attribute.MAX_HEALTH)?.value ?: 1.0
        val left = if (duel.boss.isValid && !duel.boss.isDead) duel.boss.health else 0.0
        val lost = duel.taken.values.sum()
        val lines = listOf(
            "[simulate] ${duel.profile.name} vs ${duel.weapon.label}: $why after ${seconds}s" +
                (if (left > 0) ", boss at ${left.toInt()}/${max.toInt()} HP" else ""),
            "  player would have lost ${fmt(lost / 2)} hearts (${fmt(lost / 2 / seconds)}/s): " +
                duel.taken.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${fmt(it.value / 2)}" },
            "  knight landed ${duel.knightHits} hits in ${seconds}s (${fmt(duel.knightHits.toDouble() / seconds)}/s, 1.0 = always in reach), dealt ${duel.dealt.toInt()}",
            "  abilities: " + duel.abilities.entries.sortedBy { it.key }.joinToString(", ") { "${it.key} ${it.value.get()}" }.ifEmpty { "none" },
        )
        lines.forEach { plugin.logger.info(it) }
        reportTo?.takeIf { it is Player }?.let { target -> lines.forEach { plugin.tell(target, it) } }
        // Clean up: the knight, the boss if it lived, and minions and drops in the arena.
        listOf(duel.knight, duel.boss).forEach { e -> e.scheduler.run(plugin, { if (e.isValid) e.remove() }, null) }
        Bukkit.getRegionScheduler().runDelayed(plugin, duel.origin, {
            duel.origin.getNearbyEntities(12.0, 8.0, 12.0).filter { it !is Player }.forEach { it.remove() }
            (-1..1).forEach { dx -> (-1..1).forEach { dz -> duel.origin.world.getChunkAt((duel.origin.blockX shr 4) + dx, (duel.origin.blockZ shr 4) + dz).isForceLoaded = false } }
        }, 40L)
    }

    private fun fmt(value: Double) = "%.1f".format(java.util.Locale.ROOT, value)

    companion object {
        const val TAG = "femmobs.simulation"
        const val DUMMY_TAG = "femmobs.test_knight"
        private const val TIMEOUT_SECONDS = 300
        /** Full-charge sword swings per second (attack speed 1.6). */
        private const val SWINGS_PER_SECOND = 1.6

        fun isDummy(entity: Entity) = DUMMY_TAG in entity.scoreboardTags
    }
}
