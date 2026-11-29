package dev.femmobs

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.ArgumentBuilder
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Balance testing. A "test knight" (a mob in the kit's armor, 1024 health so the whole fight plays out) fights
 * in a small walled arena. Its hits count as a player with the kit's sword: a full-charge swing every 0.625 s,
 * half of them crits, Smite only on undead and with smite-resistance applied. Bosses treat knights like players,
 * abilities included. Reports say how many hearts a player would have lost, to what, and how long it took.
 *
 * - `/femmobs simulate <boss|all> <kit>`: one boss alone.
 * - `/femmobs simulate event <event|all> <kit>`: an event's whole roster (escort and boss) at once, packed into
 *   the arena. Worst case: in a real event mobs are spread out and players share the work.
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

    private inner class Duel(val title: String, val weapon: Weapon, val knight: LivingEntity, val origin: Location, val isEvent: Boolean) {
        val enemies: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        val total: Int get() = spawned
        var spawned = 0
        val startedAt = System.currentTimeMillis()
        val taken = ConcurrentHashMap<String, Double>()
        val abilities = ConcurrentHashMap<String, AtomicInteger>()
        val kills = ConcurrentHashMap<String, AtomicInteger>()
        var knightHits = 0
        var dealt = 0.0
        @Volatile var finished = false
        val seconds: Long get() = (System.currentTimeMillis() - startedAt) / 1000
    }

    private val byEnemy = ConcurrentHashMap<UUID, Duel>()
    private val byKnight = ConcurrentHashMap<UUID, Duel>()
    @Volatile private var reportTo: CommandSender? = null

    /** True for the knight and the mobs it fights; their deaths aren't announced. */
    fun isSimulated(entity: Entity) = TAG in entity.scoreboardTags || isDummy(entity)

    // ---------------------------------------------------------------- commands

    private fun suggest(values: () -> List<String>) = SuggestionProvider<CommandSourceStack> { _, builder ->
        values().filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    private fun bossKeys(): List<String> = plugin.allProfiles().filter { it.boss != null || it.smiteResistance > 0 }.map { it.key }
    private val kits = listOf("sharpness", "smite", "iron", "both", "all")

    /** `<kit>` then optional `<x> <y> <z>`; [run] gets the sender, the arena row's start and the kit argument. */
    private fun kitArgs(nameArg: String, run: (CommandSender, Location, String, String) -> Unit): ArgumentBuilder<CommandSourceStack, *> =
        Commands.argument("kit", StringArgumentType.word()).suggests(suggest { kits })
            .executes { ctx ->
                val sender = ctx.source.sender
                if (sender !is Player) { sender.say("From the console, add coordinates: ... <kit> <x> <y> <z>"); return@executes 0 }
                sender.scheduler.run(plugin, {
                    val ahead = sender.location.clone().add(sender.location.direction.setY(0).normalize().multiply(20.0))
                    run(sender, ahead, StringArgumentType.getString(ctx, nameArg), StringArgumentType.getString(ctx, "kit"))
                }, null)
                1
            }
            .then(Commands.argument("x", IntegerArgumentType.integer()).then(Commands.argument("y", IntegerArgumentType.integer())
                .then(Commands.argument("z", IntegerArgumentType.integer()).executes { ctx ->
                    val sender = ctx.source.sender
                    run(sender, coords(ctx), StringArgumentType.getString(ctx, nameArg), StringArgumentType.getString(ctx, "kit"))
                    1
                })))

    private fun coords(ctx: CommandContext<CommandSourceStack>): Location {
        val world = (ctx.source.sender as? Player)?.world ?: Bukkit.getWorlds().first()
        return Location(world, IntegerArgumentType.getInteger(ctx, "x").toDouble(), IntegerArgumentType.getInteger(ctx, "y").toDouble(),
            IntegerArgumentType.getInteger(ctx, "z").toDouble())
    }

    fun command(): LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("simulate")
        .then(Commands.literal("event").then(Commands.argument("event", StringArgumentType.word())
            .suggests(suggest { plugin.eventSpecs.keys.toList() + "all" }).then(kitArgs("event", ::startEvents))))
        .then(Commands.argument("boss", StringArgumentType.word()).suggests(suggest { bossKeys() + "all" }).then(kitArgs("boss", ::startBosses)))

    private fun kitsFor(sender: CommandSender, arg: String): List<Weapon>? = when (arg.lowercase()) {
        "sharpness" -> listOf(Weapon.SHARPNESS)
        "smite" -> listOf(Weapon.SMITE)
        "iron" -> listOf(Weapon.IRON)
        "both" -> listOf(Weapon.SHARPNESS, Weapon.SMITE)
        "all" -> Weapon.entries.toList()
        else -> { plugin.tell(sender, "Kit must be sharpness, smite, iron, both (sharpness and smite) or all."); null }
    }

    private fun startBosses(sender: CommandSender, at: Location, bossArg: String, kitArg: String) {
        val keys = if (bossArg.equals("all", true)) bossKeys() else listOfNotNull(bossKeys().firstOrNull { it.equals(bossArg, true) })
        if (keys.isEmpty()) { plugin.tell(sender, "Unknown boss '$bossArg'. Bosses: ${bossKeys().joinToString(", ")}, or all."); return }
        val weapons = kitsFor(sender, kitArg) ?: return
        var index = 0
        for (key in keys) for (weapon in weapons) {
            val profile = plugin.profileFor(key)!!
            launch(row(at, index++), "${profile.name} vs ${weapon.label}", weapon, isEvent = false) { listOf(profile) }
        }
        reportTo = sender
        plugin.tell(sender, "Started $index simulated fight(s). Results go to the server log (and to you) as each one ends, at most 5 minutes.")
    }

    private fun startEvents(sender: CommandSender, at: Location, eventArg: String, kitArg: String) {
        val specs = if (eventArg.equals("all", true)) plugin.eventSpecs.values.toList()
            else listOfNotNull(plugin.eventSpecs[eventArg.lowercase()])
        if (specs.isEmpty()) { plugin.tell(sender, "Unknown event '$eventArg'. Events: ${plugin.eventSpecs.keys.joinToString(", ")}, or all."); return }
        val weapons = kitsFor(sender, kitArg) ?: return
        var index = 0
        for (spec in specs) for (weapon in weapons) {
            launch(row(at, index++), "${spec.name} (${spec.difficulty.label}) vs ${weapon.label}", weapon, isEvent = true) {
                val roster = if (spec.exact) spec.roster.flatMap { entry -> List(entry.amount!!) { entry.profile } } else List(spec.mobs) { spec.pickProfile() }
                roster + listOfNotNull(spec.boss)
            }
        }
        reportTo = sender
        plugin.tell(sender, "Started $index simulated event(s), each with its whole roster at once. Results go to the server log (and to you).")
    }

    /** Arenas side by side, 48 blocks apart along X. */
    private fun row(at: Location, index: Int) = Location(at.world, at.blockX + index * 48.0 + 0.5, at.blockY.toDouble(), at.blockZ + 0.5)

    private fun launch(origin: Location, title: String, weapon: Weapon, isEvent: Boolean, roster: () -> List<MobProfile>) {
        val world = origin.world
        val chunks = (-1..1).flatMap { dx -> (-1..1).map { dz -> (origin.blockX shr 4) + dx to (origin.blockZ shr 4) + dz } }
        CompletableFuture.allOf(*chunks.map { (cx, cz) -> world.getChunkAtAsync(cx, cz) }.toTypedArray()).whenComplete { _, _ ->
            Bukkit.getRegionScheduler().execute(plugin, origin) {
                // Vanilla stops running mobs in a world with no players unless chunks are force-loaded.
                chunks.forEach { (cx, cz) -> world.getChunkAt(cx, cz).isForceLoaded = true }
                buildArena(world, origin)
                val knight = world.spawn(origin.clone().add(-6.0, 0.0, 0.0), Vindicator::class.java) { dressKnight(it, weapon) }
                val duel = Duel(title, weapon, knight, origin, isEvent)
                byKnight[knight.uniqueId] = duel
                val random = ThreadLocalRandom.current()
                roster().forEachIndexed { i, profile ->
                    val spot = if (!isEvent) origin.clone().add(5.0, 0.0, 0.0)
                        else origin.clone().add(random.nextDouble(-2.0, 8.0), 0.0, random.nextDouble(-8.0, 8.0))
                    val mob = plugin.spawnProfile(profile, spot) { it.addScoreboardTag(TAG) }
                    duel.enemies.add(mob.uniqueId)
                    byEnemy[mob.uniqueId] = duel
                    duel.spawned++
                }
                knight.scheduler.runAtFixedRate(plugin, { task -> if (!watch(duel)) task.cancel() }, { finish(duel, "knight unloaded") }, 20L, 20L)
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
        listOf(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND, EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)
            .forEach { runCatching { equipment.setDropChance(it, 0f) } }
    }

    private fun alive(duel: Duel): List<LivingEntity> =
        duel.enemies.mapNotNull { Bukkit.getEntity(it) as? LivingEntity }.filter { it.isValid && !it.isDead }

    /** Every second on the knight's thread: keep everyone on each other, end the fight when it's decided. */
    private fun watch(duel: Duel): Boolean {
        if (duel.finished) return false
        if (!duel.knight.isValid || duel.knight.isDead) { finish(duel, "knight died"); return false }
        val left = alive(duel)
        if (left.isEmpty()) { finish(duel, if (duel.isEvent) "all ${duel.total} mobs killed" else "boss killed"); return false }
        if (duel.seconds >= TIMEOUT_SECONDS) { finish(duel, "time limit"); return false }
        // The knight fights the closest enemy, like a player clearing the nearest threat.
        val focus = left.minBy { it.location.distanceSquared(duel.knight.location) }
        (duel.knight as? Mob)?.let { if (it.target?.isValid != true || it.target!!.uniqueId !in duel.enemies) it.target = focus }
        left.forEach { enemy -> (enemy as? Mob)?.let { if (it.target != duel.knight) it.target = duel.knight } }
        return true
    }

    // ---------------------------------------------------------------- damage

    /** The knight's swing becomes what a player would deal in that time: 1.6 full-charge swings, half crits. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onKnightHit(event: EntityDamageByEntityEvent) {
        val duel = byKnight[event.damager.uniqueId] ?: return
        event.isCancelled = true
        val target = event.entity as? LivingEntity ?: return
        if (target.uniqueId !in duel.enemies) return
        val profile = plugin.profileOf(target)
        val weakness = duel.knight.getPotionEffect(PotionEffectType.WEAKNESS)?.let { 4.0 * (it.amplifier + 1) } ?: 0.0
        val sword = max(0.0, duel.weapon.sword - weakness)
        // Smite only works on undead (a vindicator takes none of it).
        val bonus = if (duel.weapon.enchantment == Enchantment.SMITE && !Tag.ENTITY_TYPES_SENSITIVE_TO_SMITE.isTagged(target.type)) 0.0 else duel.weapon.bonus
        fun hit(raw: Double): Double {
            var d = raw
            val resistance = profile?.smiteResistance ?: 0.0
            if (duel.weapon.enchantment == Enchantment.SMITE && bonus > 0 && resistance > 0) {
                val full = duel.weapon.sword + bonus
                d *= (full - bonus * resistance) / full
            }
            val armor = target.getAttribute(Attribute.ARMOR)?.value ?: 0.0
            val toughness = target.getAttribute(Attribute.ARMOR_TOUGHNESS)?.value ?: 0.0
            val f = 2 + toughness / 4
            val g = min(max(armor - d / f, armor * 0.2), 20.0)
            d *= 1 - g / 25
            val epf = listOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)
                .sumOf { target.equipment?.getItem(it)?.getEnchantmentLevel(Enchantment.PROTECTION) ?: 0 }
            d *= 1 - min(epf, 20) / 25.0
            target.getPotionEffect(PotionEffectType.RESISTANCE)?.let { d *= max(0.0, 1 - 0.2 * (it.amplifier + 1)) }
            return d
        }
        val damage = SWINGS_PER_SECOND * (0.5 * hit(sword + bonus) + 0.5 * hit(sword * 1.5 + bonus))
        duel.knightHits++
        duel.dealt += damage
        if (target.health - damage <= 0) {
            duel.kills.computeIfAbsent(nameOf(target)) { AtomicInteger() }.incrementAndGet()
            target.health = 0.0
        } else target.health = target.health - damage
    }

    private fun nameOf(entity: Entity): String = plugin.profileOf(entity)?.name ?: entity.type.name.lowercase().replace('_', ' ')

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onKnightHurt(event: EntityDamageEvent) {
        val duel = byKnight[event.entity.uniqueId] ?: return
        val damager = (event as? EntityDamageByEntityEvent)?.damager
        val source = (damager as? Projectile)?.shooter as? Entity ?: damager
        val kind = when {
            source == null -> event.cause.name.lowercase().replace('_', ' ')
            BossFeature.MINION_TAG in source.scoreboardTags -> "summoned minions"
            source.uniqueId !in duel.enemies -> event.cause.name.lowercase().replace('_', ' ')
            duel.isEvent -> nameOf(source) + if (BossFeature.inAbility.get()) " (abilities)" else ""
            damager is Projectile -> "fireballs/arrows"
            BossFeature.inAbility.get() -> "abilities"
            else -> "melee"
        }
        duel.taken.merge(kind, event.finalDamage, Double::plus)
    }

    fun onAbility(boss: Entity, type: AbilityType) {
        byEnemy[boss.uniqueId]?.abilities?.computeIfAbsent(type.name.lowercase()) { AtomicInteger() }?.incrementAndGet()
    }

    // ---------------------------------------------------------------- results

    private fun finish(duel: Duel, why: String) {
        if (duel.finished) return
        duel.finished = true
        byKnight.remove(duel.knight.uniqueId)
        duel.enemies.forEach { byEnemy.remove(it) }
        val seconds = duel.seconds.coerceAtLeast(1)
        val left = alive(duel)
        val lost = duel.taken.values.sum()
        val lines = mutableListOf(
            "[simulate] ${duel.title}: $why after ${seconds}s" + when {
                left.isEmpty() -> ""
                duel.isEvent -> ", ${left.size}/${duel.total} mobs left"
                else -> ", boss at ${left.first().health.toInt()}/${(left.first().getAttribute(Attribute.MAX_HEALTH)?.value ?: 0.0).toInt()} HP"
            },
            "  player would have lost ${fmt(lost / 2)} hearts (${fmt(lost / 2 / seconds)}/s): " +
                duel.taken.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${fmt(it.value / 2)}" },
            "  knight landed ${duel.knightHits} hits in ${seconds}s (${fmt(duel.knightHits.toDouble() / seconds)}/s, 1.0 = always in reach)",
        )
        if (duel.abilities.isNotEmpty()) lines += "  abilities: " + duel.abilities.entries.sortedBy { it.key }.joinToString(", ") { "${it.key} ${it.value.get()}" }
        lines.forEach { plugin.logger.info(it) }
        reportTo?.takeIf { it is Player }?.let { target -> lines.forEach { plugin.tell(target, it) } }
        // Clean up the knight, survivors, minions and drops in the arena.
        (left + duel.knight).forEach { e -> e.scheduler.run(plugin, { if (e.isValid) e.remove() }, null) }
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
