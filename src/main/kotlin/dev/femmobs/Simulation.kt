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
import kotlin.math.roundToInt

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
        /** The average player: full diamond with Protection III, diamond sword with Sharpness IV. */
        DIAMOND("diamond Protection III, Sharpness IV diamond sword", 7.0, 2.5, Material.DIAMOND_SWORD, Enchantment.SHARPNESS, 4, "DIAMOND", 3),
        /** A mid-game player: full iron with Protection II, iron sword with Sharpness III. */
        IRON("iron Protection II, Sharpness III iron sword", 6.0, 2.0, Material.IRON_SWORD, Enchantment.SHARPNESS, 3, "IRON", 2),
    }

    /** One `/femmobs simulate` run: says when every fight in it is over, with a short summary. */
    private inner class Batch(val sender: CommandSender, val total: Int, val command: String) {
        val startedAt: java.time.LocalDateTime = java.time.LocalDateTime.now()
        /** Every fight's full report, written to the results file at the end. */
        val reports = java.util.Collections.synchronizedList(mutableListOf<Pair<String, List<String>>>())
        val done = AtomicInteger(0)
        val results = java.util.Collections.synchronizedList(mutableListOf<String>())
    }

    private inner class Duel(
        val title: String, val weapon: Weapon, val knights: List<LivingEntity>, val origin: Location, val isEvent: Boolean,
        val batch: Batch, val saved: List<org.bukkit.block.BlockState>, val bossHealth: Double,
        /** Plays like a player using tactics: shield, dodging area attacks, getting out of fire and poison. */
        val tactics: Boolean,
    ) {
        val blocked = AtomicInteger(0)
        val dodged = AtomicInteger(0)
        val knight: LivingEntity get() = knights.first()
        /** The event's boss (or the boss fought alone): takes less damage when scaled for more players. */
        val bossIds: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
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

    /** True for the knight and the mobs it fights; their deaths aren't announced. */
    fun isSimulated(entity: Entity) = TAG in entity.scoreboardTags || isDummy(entity)

    // ---------------------------------------------------------------- commands

    private fun suggest(values: () -> List<String>) = SuggestionProvider<CommandSourceStack> { _, builder ->
        values().filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    private fun bossKeys(): List<String> = plugin.allProfiles().filter { it.boss != null || it.smiteResistance > 0 }.map { it.key }
    private val kits = listOf("sharpness", "smite", "diamond", "iron", "gear", "both", "all") +
        listOf("gear-tactics", "sharpness-2", "sharpness-2-tactics", "sharpness-3", "sharpness-3-tactics", "all-2", "all-4")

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

    /** "sharpness-3" = the sharpness kit with 3 players (default 1); "gear-2-tactics" also plays with tactics. */
    private fun playersIn(arg: String): Int = arg.split('-').drop(1).firstNotNullOfOrNull { it.toIntOrNull() }?.coerceIn(1, 8) ?: 1
    private fun tacticsIn(arg: String): Boolean = arg.split('-').drop(1).any { it.equals("tactics", true) }

    private fun kitsFor(sender: CommandSender, arg: String): List<Weapon>? = when (arg.lowercase().substringBefore('-')) {
        "sharpness" -> listOf(Weapon.SHARPNESS)
        "smite" -> listOf(Weapon.SMITE)
        "iron" -> listOf(Weapon.IRON)
        "diamond" -> listOf(Weapon.DIAMOND)
        "gear" -> listOf(Weapon.IRON, Weapon.DIAMOND, Weapon.SHARPNESS)
        "both" -> listOf(Weapon.SHARPNESS, Weapon.SMITE)
        "all" -> Weapon.entries.toList()
        else -> { plugin.tell(sender, "Kit must be sharpness, smite, diamond, iron, gear (iron, diamond and netherite), both (sharpness and smite) or all, with -<players> for a group and -tactics to play carefully (e.g. gear-tactics, sharpness-2-tactics)."); null }
    }

    private fun startBosses(sender: CommandSender, at: Location, bossArg: String, kitArg: String) {
        val keys = if (bossArg.equals("all", true)) bossKeys() else listOfNotNull(bossKeys().firstOrNull { it.equals(bossArg, true) })
        if (keys.isEmpty()) { plugin.tell(sender, "Unknown boss '$bossArg'. Bosses: ${bossKeys().joinToString(", ")}, or all."); return }
        val weapons = kitsFor(sender, kitArg) ?: return
        val players = playersIn(kitArg)
        val tactics = tacticsIn(kitArg)
        var index = 0
        val batch = Batch(sender, keys.size * weapons.size, "simulate $bossArg $kitArg")
        for (key in keys) for (weapon in weapons) {
            val profile = plugin.profileFor(key)!!
            launch(row(at, index++), "${profile.name} vs ${group(players)}${weapon.label}${style(tactics)}", weapon, isEvent = false, batch, players, tactics) { listOf(profile) to profile }
        }
        plugin.tell(sender, "Started $index simulated fight(s). Each result comes as it ends (at most 5 minutes), then a summary; the arenas are removed afterwards.")
    }

    private fun startEvents(sender: CommandSender, at: Location, eventArg: String, kitArg: String) {
        val specs = if (eventArg.equals("all", true)) plugin.eventSpecs.values.toList()
            else listOfNotNull(plugin.eventSpecs[eventArg.lowercase()])
        if (specs.isEmpty()) { plugin.tell(sender, "Unknown event '$eventArg'. Events: ${plugin.eventSpecs.keys.joinToString(", ")}, or all."); return }
        val weapons = kitsFor(sender, kitArg) ?: return
        val players = playersIn(kitArg)
        val tactics = tacticsIn(kitArg)
        var index = 0
        val batch = Batch(sender, specs.size * weapons.size, "simulate event $eventArg $kitArg")
        for (spec in specs) for (weapon in weapons) {
            val scale = if (players > 1) plugin.eventScaling.mobMultiplier(players, spec.mobsPerPlayer) else 1.0
            launch(row(at, index++), "${spec.name} (${spec.difficulty.label}) vs ${group(players)}${weapon.label}${style(tactics)}", weapon, isEvent = true, batch, players, tactics) {
                val roster = if (spec.exact) spec.roster.flatMap { entry -> List(entry.amount!!) { entry.profile } } else List(spec.mobs) { spec.pickProfile() }
                // More players: extra mobs like a real event adds (event-scaling), drawn from the same roster.
                val extra = (roster.size * scale).roundToInt() - roster.size
                val random = ThreadLocalRandom.current()
                (roster + List(extra.coerceAtLeast(0)) { roster[random.nextInt(roster.size)] } + listOfNotNull(spec.boss)) to spec.boss
            }
        }
        plugin.tell(sender, "Started $index simulated event(s), each with its whole roster at once. Each result comes as it ends, then a summary; the arenas are removed afterwards.")
    }

    private fun group(players: Int) = if (players > 1) "$players players, " else ""
    private fun style(tactics: Boolean) = if (tactics) ", with tactics" else ""

    /** Arenas side by side, 48 blocks apart along X. */
    private fun row(at: Location, index: Int) = Location(at.world, at.blockX + index * 48.0 + 0.5, at.blockY.toDouble(), at.blockZ + 0.5)

    private fun launch(origin: Location, title: String, weapon: Weapon, isEvent: Boolean, batch: Batch, players: Int, tactics: Boolean,
                       roster: () -> Pair<List<MobProfile>, MobProfile?>) {
        val world = origin.world
        val chunks = (-1..1).flatMap { dx -> (-1..1).map { dz -> (origin.blockX shr 4) + dx to (origin.blockZ shr 4) + dz } }
        CompletableFuture.allOf(*chunks.map { (cx, cz) -> world.getChunkAtAsync(cx, cz) }.toTypedArray()).whenComplete { _, _ ->
            Bukkit.getRegionScheduler().execute(plugin, origin) {
                // Vanilla stops running mobs in a world with no players unless chunks are force-loaded.
                chunks.forEach { (cx, cz) -> world.getChunkAt(cx, cz).isForceLoaded = true }
                val saved = buildArena(world, origin)
                val knights = (0 until players).map { i ->
                    world.spawn(origin.clone().add(-6.0, 0.0, (i - (players - 1) / 2.0) * 2.0), Vindicator::class.java) { dressKnight(it, weapon) }
                }
                val bossHealth = if (players > 1) plugin.eventScaling.bossMultiplier(players) else 1.0
                val duel = Duel(title, weapon, knights, origin, isEvent, batch, saved, bossHealth, tactics)
                knights.forEach { byKnight[it.uniqueId] = duel }
                val random = ThreadLocalRandom.current()
                val (mobs, bossProfile) = roster()
                var bossPlaced = false
                mobs.forEachIndexed { i, profile ->
                    val spot = if (!isEvent) origin.clone().add(5.0, 0.0, 0.0)
                        else origin.clone().add(random.nextDouble(-2.0, 8.0), 0.0, random.nextDouble(-8.0, 8.0))
                    val mob = plugin.spawnProfile(profile, spot) { it.addScoreboardTag(TAG) }
                    if (!bossPlaced && profile == bossProfile && i == mobs.lastIndex) { duel.bossIds.add(mob.uniqueId); bossPlaced = true }
                    duel.enemies.add(mob.uniqueId)
                    byEnemy[mob.uniqueId] = duel
                    duel.spawned++
                }
                duel.knight.scheduler.runAtFixedRate(plugin, { task -> if (!watch(duel)) task.cancel() }, { finish(duel, "knight unloaded") }, 20L, 20L)
            }
        }
    }

    /**
     * A 21x21 floor with 6-high walls and a clear inside. Returns what was there before (block states keep chest
     * contents and the like), so [restoreArena] can put it all back. No physics, so sand above doesn't fall in.
     */
    private fun buildArena(world: World, origin: Location): List<org.bukkit.block.BlockState> {
        val y = origin.blockY
        val saved = ArrayList<org.bukkit.block.BlockState>(21 * 21 * 8)
        for (x in -10..10) for (z in -10..10) for (dy in -1..6) saved += world.getBlockAt(origin.blockX + x, y + dy, origin.blockZ + z).state
        for (x in -10..10) for (z in -10..10) {
            val wall = x == -10 || x == 10 || z == -10 || z == 10
            world.getBlockAt(origin.blockX + x, y - 1, origin.blockZ + z).setType(Material.SMOOTH_STONE, false)
            for (dy in 0..6) world.getBlockAt(origin.blockX + x, y + dy, origin.blockZ + z).setType(if (wall && dy < 6) Material.BARRIER else Material.AIR, false)
        }
        return saved
    }

    private fun restoreArena(duel: Duel) {
        duel.saved.forEach { runCatching { it.update(true, false) } }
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
        val standing = duel.knights.filter { it.isValid && !it.isDead }
        if (standing.isEmpty()) { finish(duel, if (duel.knights.size > 1) "all knights died" else "knight died"); return false }
        val left = alive(duel)
        if (left.isEmpty()) { finish(duel, if (duel.isEvent) "all ${duel.total} mobs killed" else "boss killed"); return false }
        if (duel.seconds >= TIMEOUT_SECONDS) { finish(duel, "time limit"); return false }
        // Each knight fights the closest enemy, like a player clearing the nearest threat; enemies keep a knight as target.
        standing.forEach { knight ->
            val focus = left.minBy { it.location.distanceSquared(knight.location) }
            (knight as? Mob)?.let { if (it.target?.isValid != true || it.target!!.uniqueId !in duel.enemies) it.target = focus }
        }
        left.forEach { enemy ->
            (enemy as? Mob)?.let { mob ->
                if (mob.target?.let { t -> t.isValid && !t.isDead && t in standing } != true) mob.target = standing.minBy { it.location.distanceSquared(enemy.location) }
            }
        }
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
        val attacker = event.damager as LivingEntity
        val weakness = attacker.getPotionEffect(PotionEffectType.WEAKNESS)?.let { 4.0 * (it.amplifier + 1) } ?: 0.0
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
        val scaled = if (target.uniqueId in duel.bossIds) duel.bossHealth else 1.0
        val damage = SWINGS_PER_SECOND * (0.5 * hit(sword + bonus) + 0.5 * hit(sword * 1.5 + bonus)) / scaled
        duel.knightHits++
        duel.dealt += damage
        if (target.health - damage <= 0) {
            duel.kills.computeIfAbsent(nameOf(target)) { AtomicInteger() }.incrementAndGet()
            target.health = 0.0
        } else target.health = target.health - damage
    }

    private fun nameOf(entity: Entity): String = plugin.profileOf(entity)?.name ?: entity.type.name.lowercase().replace('_', ' ')

    /**
     * Tactics (kits ending in -tactics): what a player who plays carefully avoids. Rough shares, not measured:
     * a shield blocks [SHIELD_BLOCK] of melee hits and arrows, [DODGE] of area attacks (slams, auras, lightning)
     * are stepped out of, and fire, poison and wither do [EFFECT_SHARE] (water, milk, leaving the aura).
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onKnightTactics(event: EntityDamageEvent) {
        val duel = byKnight[event.entity.uniqueId] ?: return
        if (!duel.tactics) return
        val random = ThreadLocalRandom.current()
        val byEntity = event as? EntityDamageByEntityEvent
        when {
            BossFeature.inAbility.get() -> if (random.nextDouble() < DODGE) { event.isCancelled = true; duel.dodged.incrementAndGet() }
            byEntity != null && (byEntity.damager is Projectile || event.cause == EntityDamageEvent.DamageCause.ENTITY_ATTACK ||
                event.cause == EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK) ->
                if (random.nextDouble() < SHIELD_BLOCK) { event.isCancelled = true; duel.blocked.incrementAndGet() }
            event.cause in EFFECT_CAUSES -> event.damage = event.damage * EFFECT_SHARE
        }
    }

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
        duel.knights.forEach { byKnight.remove(it.uniqueId) }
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
            (if (duel.knights.size > 1) "  each of ${duel.knights.size} players would have lost ${fmt(lost / 2 / duel.knights.size)} hearts on average (${fmt(lost / 2)} together, boss health x${fmt(duel.bossHealth)}): "
                else "  player would have lost ${fmt(lost / 2)} hearts (${fmt(lost / 2 / seconds)}/s): ") +
                duel.taken.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${fmt(it.value / 2)}" },
            "  knight landed ${duel.knightHits} hits in ${seconds}s (${fmt(duel.knightHits.toDouble() / seconds)}/s, 1.0 = always in reach)",
        )
        if (duel.tactics) lines += "  tactics: shield blocked ${duel.blocked.get()} hits, dodged ${duel.dodged.get()} area attacks"
        if (duel.abilities.isNotEmpty()) lines += "  abilities: " + duel.abilities.entries.sortedBy { it.key }.joinToString(", ") { "${it.key} ${it.value.get()}" }
        lines.forEach { plugin.logger.info(it) }
        duel.batch.reports += duel.title to lines.map { it.removePrefix("[simulate] ") }
        val sender = duel.batch.sender
        if (sender is Player) lines.forEach { plugin.tell(sender, it) }
        duel.batch.results += "${duel.title}: ${seconds}s, " +
            (if (duel.knights.size > 1) "${fmt(lost / 2 / duel.knights.size)} hearts each" else "${fmt(lost / 2)} hearts") + if (left.isEmpty()) "" else " ($why)"
        // Clean up the knight, survivors, minions and drops in the arena.
        (left + duel.knights).forEach { e -> e.scheduler.run(plugin, { if (e.isValid) e.remove() }, null) }
        Bukkit.getRegionScheduler().runDelayed(plugin, duel.origin, {
            duel.origin.getNearbyEntities(12.0, 8.0, 12.0).filter { it !is Player }.forEach { it.remove() }
            restoreArena(duel)
            (-1..1).forEach { dx -> (-1..1).forEach { dz -> duel.origin.world.getChunkAt((duel.origin.blockX shr 4) + dx, (duel.origin.blockZ shr 4) + dz).isForceLoaded = false } }
            if (duel.batch.done.incrementAndGet() == duel.batch.total) summary(duel.batch)
        }, 40L)
    }

    /** Every fight in the run has ended and its arena is gone. */
    private fun summary(batch: Batch) {
        val lines = listOf("[simulate] All ${batch.total} fight(s) are done and their arenas are removed. Hearts a player would have lost:") +
            batch.results.sorted().map { "  $it" }
        lines.forEach { plugin.logger.info(it) }
        if (batch.sender is Player) {
            batch.sender.sendMessage(Msg.line("All ${batch.total} simulated fight(s) are done; the arenas are removed.", Msg.Tone.SUCCESS))
            batch.results.sorted().forEach { batch.sender.sendMessage(Msg.detail(it)) }
        }
        saveResults(batch)
    }

    /** Writes the whole run to plugins/FemMobs/simulations/<date>_<command>.txt, so it can be read in one go. */
    private fun saveResults(batch: Batch) {
        val stamp = batch.startedAt.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
        val name = "${stamp}_${batch.command.removePrefix("simulate ").replace(Regex("[^A-Za-z0-9_-]+"), "_")}.txt"
        val world = Bukkit.getWorlds().firstOrNull()
        val text = buildList {
            add("FemMobs ${plugin.pluginMeta.version} · /femmobs ${batch.command}")
            add("Started ${batch.startedAt.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))}, " +
                "difficulty ${world?.difficulty?.name?.lowercase() ?: "?"}, config version ${plugin.config.getInt("config-version")}, ${batch.total} fight(s)")
            add("Hearts are what a player would have lost over the fight (damage to heal back), not deaths.")
            add("")
            add("== Summary")
            batch.results.sorted().forEach { add("  $it") }
            add("")
            add("== Every fight")
            batch.reports.sortedBy { it.first }.forEach { (_, lines) -> addAll(lines); add("") }
        }.joinToString(System.lineSeparator())
        val file = java.io.File(java.io.File(plugin.dataFolder, "simulations"), name)
        Bukkit.getAsyncScheduler().runNow(plugin) {
            runCatching { file.parentFile.mkdirs(); file.writeText(text) }
                .onSuccess { plugin.logger.info("[simulate] Results saved to plugins/FemMobs/simulations/$name") }
                .onFailure { plugin.logger.warning("[simulate] Couldn't save results to $name: ${it.message}") }
            if (batch.sender is Player) batch.sender.scheduler.run(plugin, {
                batch.sender.sendMessage(Msg.detail("Saved to plugins/FemMobs/simulations/$name"))
            }, null)
        }
    }

    private fun fmt(value: Double) = "%.1f".format(java.util.Locale.ROOT, value)

    companion object {
        const val TAG = "femmobs.simulation"
        const val DUMMY_TAG = "femmobs.test_knight"
        private const val TIMEOUT_SECONDS = 300
        /** Full-charge sword swings per second (attack speed 1.6). */
        private const val SWINGS_PER_SECOND = 1.6
        /** Tactics: share of melee hits and arrows a shield blocks. */
        private const val SHIELD_BLOCK = 0.5
        /** Tactics: share of boss area attacks (slams, auras, lightning) a player steps out of. */
        private const val DODGE = 0.5
        /** Tactics: share of fire, poison, wither and freezing damage still taken. */
        private const val EFFECT_SHARE = 0.6
        private val EFFECT_CAUSES = setOf(EntityDamageEvent.DamageCause.FIRE, EntityDamageEvent.DamageCause.FIRE_TICK,
            EntityDamageEvent.DamageCause.POISON, EntityDamageEvent.DamageCause.WITHER, EntityDamageEvent.DamageCause.FREEZE)

        fun isDummy(entity: Entity) = DUMMY_TAG in entity.scoreboardTags
    }
}
