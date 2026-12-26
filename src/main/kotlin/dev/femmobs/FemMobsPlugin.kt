package dev.femmobs

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.enchantments.Enchantment
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityRemoveEvent
import org.bukkit.event.entity.EntityTransformEvent
import org.bukkit.event.entity.EntityTargetLivingEntityEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.entity.ProjectileLaunchEvent
import org.bukkit.event.player.PlayerItemConsumeEvent
import org.bukkit.event.entity.ItemMergeEvent
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.world.EntitiesLoadEvent
import org.bukkit.permissions.Permission
import org.bukkit.permissions.PermissionDefault
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.util.Vector
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt
import org.bukkit.attribute.Attribute
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level

class FemMobsPlugin : JavaPlugin(), Listener {
    private class Settings(
        val profiles: Map<String, MobProfile>,
        /** Most mobs one event (or one free spawn) may create; config key `max-mobs-per-wave`. */
        val maxMobs: Int,
        val spawnDistance: Double,
        val events: Map<String, EventSpec>,
        val maxEventRadius: Int,
        val schedule: ScheduleSpec,
        val noSpawnZones: NoSpawnZones,
        val abilitiesIgnoreArmor: Boolean,
        val scaling: ScalingSpec,
        val bossLoot: BossLootSettings,
        val fightReports: FightReportSettings,
        val chat: ChatMessages,
        val structures: StructureSettings,
        val stacking: StackSettings,
        /** `main-world` in config.yml; "" = the server's first world. */
        val mainWorld: String = "",
    )

    @Volatile private lateinit var settings: Settings
    private var ownsAdminPermission = false
    internal lateinit var traders: TraderFeature
    internal lateinit var events: EventFeature
    private lateinit var bosses: BossFeature
    private lateinit var loot: BossLootFeature
    internal lateinit var fights: FightRecorder
    internal lateinit var structures: StructureFeature
    internal lateinit var instances: InstanceFeature
    internal lateinit var bodies: BodyFeature
    internal lateinit var stacker: StackFeature
    internal lateinit var simulation: SimulationFeature
    internal lateinit var npcs: NpcFeature
    internal lateinit var dialogs: DialogFeature

    internal val eventSpecs: Map<String, EventSpec> get() = settings.events
    internal val maxEventRadius: Int get() = settings.maxEventRadius
    internal val schedule: ScheduleSpec get() = settings.schedule
    internal val noSpawnZones: NoSpawnZones get() = settings.noSpawnZones

    /**
     * The world FemMobs uses when nothing else names one (`main-world` in config.yml, else the server's first world):
     * where players go back when their spot is gone, the default world of the schedule and no-spawn zones, and so on.
     */
    internal fun mainWorld(): World =
        (if (::settings.isInitialized) settings.mainWorld else "").takeIf { it.isNotEmpty() }?.let(Bukkit::getWorld) ?: Bukkit.getWorlds()[0]
    internal val abilitiesIgnoreArmor: Boolean get() = settings.abilitiesIgnoreArmor
    internal val eventScaling: ScalingSpec get() = settings.scaling
    internal val bossLoot: BossLootSettings get() = settings.bossLoot
    internal val fightReports: FightReportSettings get() = settings.fightReports
    /** Bosses whose drops follow boss-loot: profiles with `boss:` and the boss of an event. */
    internal fun isLootBoss(entity: Entity): Boolean = profileOf(entity)?.boss != null || events.isEventBoss(entity)
    internal val maxMobsPerEvent: Int get() = settings.maxMobs
    internal fun eventHealthMultiplier(entity: Entity): Double = events.healthMultiplier(entity)
    internal val chat: ChatMessages get() = settings.chat
    internal val structureSettings: StructureSettings get() = settings.structures
    internal val stackSettings: StackSettings get() = settings.stacking

    internal fun profileFor(key: String): MobProfile? = settings.profiles[key]
    internal fun allProfiles(): Collection<MobProfile> = settings.profiles.values

    /** The profile a FemMobs mob was spawned from, via its `femmobs.profile.<key>` tag. */
    internal fun profileOf(entity: Entity): MobProfile? = entity.scoreboardTags
        .firstOrNull { it.startsWith(BossFeature.PROFILE_TAG_PREFIX) }
        ?.let { settings.profiles[it.removePrefix(BossFeature.PROFILE_TAG_PREFIX)] }

    /** A boss summoned [minion]: it joins the boss's event so it's tracked and cleaned up with it. */
    internal fun adoptMinion(boss: Entity, minion: LivingEntity) {
        if (!instances.adopt(boss, minion)) events.adopt(boss, minion)
    }

    /** Mob profiles: every .yml file in plugins/FemMobs/mobs/. */
    internal val mobFolder = ContentFolder(this, "mobs", BUNDLED_MOB_FILES, lowercaseIds = false)
    /** Events: every .yml file in plugins/FemMobs/events/. */
    internal val eventFolder = ContentFolder(this, "events", BUNDLED_EVENT_FILES, lowercaseIds = true)

    /**
     * Bukkit fills in any key missing from config.yml from the jar's copy. FemMobs doesn't want that: a server that
     * leaves a section out (to make a different server) must not get the bundled one back without seeing it. Every
     * setting has its default in code instead.
     */
    override fun reloadConfig() {
        super.reloadConfig()
        config.setDefaults(YamlConfiguration())
    }

    override fun onEnable() {
        saveDefaultConfig()
        if (!File(dataFolder, "messages.yml").exists()) saveResource("messages.yml", false)
        migrateConfigIfNeeded()
        mobFolder.createIfMissing()
        eventFolder.createIfMissing()
        // A mistake in mobs/ or events/ must not take the whole plugin down (NPCs, dialogs and traders would go too):
        // start without them, say why, and /femmobs reload once it's fixed.
        settings = try { loadSettings() } catch (e: IllegalArgumentException) {
            logger.severe("${e.message} (no FemMobs mobs or events until it's fixed and you run /femmobs reload)")
            loadSettings(withoutContent = true)
        }
        traders = TraderFeature(this, dataFolder)
        traders.load()
        events = EventFeature(this)
        bosses = BossFeature(this)
        loot = BossLootFeature(this)
        fights = FightRecorder(this)
        structures = StructureFeature(this)
        structures.load()
        bodies = BodyFeature(this)
        bodies.applySettings(config.getBoolean("mob-bodies.enabled", false))
        instances = InstanceFeature(this, dataFolder)
        try { instances.load(settings.profiles) } catch (e: Exception) { logger.severe("instances.yml: ${e.message} (instances are off until it's fixed and reloaded)") }
        Bukkit.getAsyncScheduler().runNow(this) { fights.prune() }
        stacker = StackFeature(this)
        simulation = SimulationFeature(this)
        dialogs = DialogFeature(this, dataFolder)
        dialogs.load()
        Bedrock.init(this)
        ViaSupport.init(this)
        // After start-up (Floodgate/ViaVersion enable around the same time): report crossplay status.
        Bukkit.getGlobalRegionScheduler().runDelayed(this, {
            logger.info(Bedrock.status())
            logger.info(ViaSupport.status())
        }, 20L)
        npcs = NpcFeature(this, dataFolder, dialogs)
        npcs.load()
        events.applySchedule()
        structures.applySettings()
        stacker.applySettings()
        server.pluginManager.registerEvents(this, this)
        server.pluginManager.registerEvents(traders, this)
        server.pluginManager.registerEvents(stacker, this)
        server.pluginManager.registerEvents(simulation, this)
        server.pluginManager.registerEvents(npcs, this)
        server.pluginManager.registerEvents(NpcProtection(this) { npcs.zones }, this)
        server.pluginManager.registerEvents(dialogs, this)
        server.pluginManager.registerEvents(instances, this)
        server.pluginManager.registerEvents(bodies, this)
        server.pluginManager.registerEvents(SpawnerFeature(this), this)
        instances.start()
        val adminPermission = server.pluginManager.getPermission(PERMISSION)
        if (adminPermission == null) {
            server.pluginManager.addPermission(Permission(PERMISSION, PermissionDefault.FALSE))
            ownsAdminPermission = true
        } else {
            adminPermission.setDefault(PermissionDefault.FALSE)
        }
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            event.registrar().register(buildCommand(), "FemMobs admin commands")
            // NPCs get their own /npc (also still /npc). Takes over FancyNpcs' /npc; theirs stays /fancynpcs:npc.
            event.registrar().register(npcs.command().requires { source -> isAdmin(source.sender) }.build(), "FemMobs NPCs")
            // Themed top-level commands; every one still works under /femmobs too.
            fun alias(name: String, builder: com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack>, description: String) {
                val node = builder.build()
                val top = Commands.literal(name).requires { source -> isAdmin(source.sender) }
                node.command?.let { top.executes(it) }
                node.children.forEach { top.then(it) }
                event.registrar().register(top.build(), description)
            }
            alias("event", events.command(), "FemMobs server events: start, stop, list, schedule")
            alias("villager", traders.command(), "FemMobs custom villagers and traders")
            alias("structure", structures.command(), "FemMobs structure respawns")
            alias("stacking", stacker.command(), "FemMobs mob stacking")
            alias("dialog", dialogs.command(), "FemMobs dialogs")
            event.registrar().register(instances.command(::isAdmin).build(), "FemMobs arenas, dungeons and mazes")
            event.registrar().register(Commands.literal("mob").requires { source -> isAdmin(source.sender) }
                .then(spawnArguments()).executes { ctx -> sendHelp(ctx.sender) }.build(), "Spawn a FemMobs mob or boss in front of you")
        }
        // After a PlugManX reload, event mobs from the previous instance may still be loaded.
        Bukkit.getGlobalRegionScheduler().runDelayed(this, { sweepOrphansNearPlayers(null) }, 20L)
    }

    /** The void generator for instance worlds, by name (Multiverse-Core creates them with generator "FemMobs"). */
    override fun getDefaultWorldGenerator(worldName: String, id: String?): org.bukkit.generator.ChunkGenerator = VoidGenerator()

    override fun onDisable() {
        if (::traders.isInitialized) traders.clearDrafts()
        val folia = isFolia()
        if (::events.isInitialized) events.shutdown(folia)
        if (::bosses.isInitialized) bosses.shutdown()
        if (::structures.isInitialized) structures.shutdown()
        if (::instances.isInitialized) instances.shutdown()
        if (::bodies.isInitialized) bodies.shutdown()
        if (::stacker.isInitialized) stacker.shutdown()
        if (::fights.isInitialized) fights.shutdown()
        if (::npcs.isInitialized) npcs.shutdown()
        if (::dialogs.isInitialized) dialogs.shutdown()
        if (ownsAdminPermission && server.pluginManager.getPermission(PERMISSION) != null) {
            server.pluginManager.removePermission(PERMISSION)
        }
    }

    // ---------------------------------------------------------------- commands

    private fun buildCommand() = Commands.literal("femmobs")
        .requires { source -> isAdmin(source.sender) }
        .then(Commands.literal("spawn").then(spawnArguments()))
        .then(Commands.literal("status").executes { ctx -> status(ctx.sender) })
        .then(Commands.literal("fights")
            .executes { ctx -> fights.summary(ctx.source.sender, 0); 1 }
            .then(Commands.argument("days", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 3650))
                .executes { ctx -> fights.summary(ctx.source.sender, com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "days")); 1 }))
        .then(Commands.literal("cleanup").executes { ctx -> sweepOrphansNearPlayers(ctx.sender); Command.SINGLE_SUCCESS })
        .then(Commands.literal("reload").executes { ctx -> reload(ctx.sender) })
        .then(Commands.literal("gui").executes { ctx -> openGui(ctx.sender) })
        .then(traders.command())
        .then(events.command())
        .then(structures.command())
        .then(stacker.command())
        .then(simulation.command())
        .then(npcs.command())
        .then(dialogs.command())
        .then(Commands.literal("help").executes { ctx -> sendHelp(ctx.sender) })
        .executes { ctx -> sendHelp(ctx.sender) }
        .build()

    /** `<mob> [amount]`, shared by /mob and /mob. */
    private fun spawnArguments() = Commands.argument("mob", StringArgumentType.word()).suggests(mobSuggestions)
        .executes { ctx -> spawnCommand(ctx.sender, StringArgumentType.getString(ctx, "mob"), 1) }
        .then(Commands.argument("amount", IntegerArgumentType.integer(1, 64))
            .executes { ctx -> spawnCommand(ctx.sender, StringArgumentType.getString(ctx, "mob"), IntegerArgumentType.getInteger(ctx, "amount")) })

    private val CommandContext<CommandSourceStack>.sender: CommandSender get() = source.sender

    /** femmobs.admin defaults to false (grant it with LuckPerms); the server console (also over RCON) is always allowed. */
    private fun isAdmin(sender: CommandSender) = sender is ConsoleCommandSender || sender is RemoteConsoleCommandSender || sender.hasPermission(PERMISSION)

    private val mobSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        settings.profiles.keys.filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    private fun findProfile(key: String): MobProfile? =
        settings.profiles[key] ?: settings.profiles.values.firstOrNull { it.key.equals(key, ignoreCase = true) }

    private fun status(sender: CommandSender): Int {
        sender.sendMessage(Msg.text("admin.status.title", tone = Msg.Tone.INFO))
        val runningEvents = events.running
        if (runningEvents.isEmpty()) sender.sendMessage(Msg.detailText("admin.status.no-events"))
        else runningEvents.forEach { sender.sendMessage(Msg.detailText("admin.status.event", "event" to it)) }
        sender.sendMessage(Msg.detailText("admin.status.structures", "state" to onOffText(settings.structures.enabled),
            "active" to structures.activeCount, "alive" to structures.aliveTotal, "max" to settings.structures.maxMobsTotal, "resting" to structures.restingCount))
        sender.sendMessage(Msg.detailText("admin.status.stacking", "state" to onOffText(settings.stacking.enabled)))
        sender.sendMessage(Msg.detailText("admin.status.bedrock", "summary" to Bedrock.summary()))
        sender.sendMessage(Msg.detailText("admin.status.viaversion", "summary" to ViaSupport.summary()))
        return Command.SINGLE_SUCCESS
    }

    private fun reload(sender: CommandSender): Int {
        Bukkit.getGlobalRegionScheduler().execute(this) {
            val stopped = events.running.size
            events.stopAll()
            try {
                reloadConfig()
                migrateConfigIfNeeded()
                mobFolder.createIfMissing()
                eventFolder.createIfMissing()
                settings = loadSettings()
                traders.load()
                dialogs.load()
                npcs.load()
                events.applySchedule()
                structures.applySettings()
                stacker.applySettings()
                // instances.yml is content of its own: a mistake there (say, a mob that's no longer in mobs/) keeps
                // the instances as they were instead of failing the whole reload, like it turns them off at start-up.
                val instanceError = try { instances.load(settings.profiles); null } catch (e: Exception) { e.message }
                instanceError?.let { logger.warning("instances.yml: $it (kept the previous instance settings)") }
                bodies.applySettings(config.getBoolean("mob-bodies.enabled", false))
                val note = if (stopped == 0) Component.empty() else Texts.parse("admin.reload.stopped-events", "count" to stopped)
                tellText(sender, "admin.reload.done", "mobs" to settings.profiles.size, "events" to settings.events.size, "traders" to traders.count,
                    "npcs" to npcs.count, "dialogs" to dialogs.count, "stopped" to note)
                instanceError?.let { tellText(sender, "admin.reload.instances-failed", "error" to it) }
                if (loadWarnings.isNotEmpty()) tellText(sender, "admin.reload.left-out", "count" to loadWarnings.size, "list" to loadWarnings.take(3).joinToString("; "),
                    "more" to if (loadWarnings.size > 3) Texts.parse("admin.reload.more-in-console") else Component.empty(), tone = Msg.Tone.ERROR)
            } catch (e: Exception) {
                logger.warning("Reload failed: ${e.message}")
                tellText(sender, "admin.reload.failed", "error" to e.message)
            }
        }
        return Command.SINGLE_SUCCESS
    }

    private fun spawnCommand(sender: CommandSender, mobKey: String, amount: Int): Int {
        if (sender !is Player) { sender.reply("admin.spawn.only-players"); return 0 }
        val profile = findProfile(mobKey)
        if (profile == null) {
            sender.reply("admin.spawn.unknown-mob", "mob" to mobKey, "mobs" to settings.profiles.keys.joinToString(", "))
            return 0
        }
        spawnInFront(sender, profile, amount)
        return Command.SINGLE_SUCCESS
    }

    private fun openGui(sender: CommandSender): Int {
        if (sender !is Player) { sender.reply("admin.menu.only-players"); return 0 }
        sender.scheduler.run(this, { openMainMenu(sender) }, null)
        return Command.SINGLE_SUCCESS
    }

    private fun sendHelp(sender: CommandSender): Int {
        val platform = if (isFolia()) "Folia" else "Paper"
        val bosses = settings.profiles.values.count { it.boss != null }
        sender.sendMessage(Msg.text("admin.help.title", "version" to pluginMeta.version, "platform" to platform, tone = Msg.Tone.INFO))
        sender.sendMessage(Msg.detailText("admin.help.summary", "mobs" to settings.profiles.size, "bosses" to bosses,
            "events" to settings.events.size, "traders" to traders.count, "schedule" to onOffText(settings.schedule.enabled)))
        listOf(
            "/femmobs gui" to "admin.help.gui",
            "/event start <event> <radius>" to "admin.help.event-start",
            "/event stop [event]" to "admin.help.event-stop",
            "/event list" to "admin.help.event-list",
            "/event schedule [now]" to "admin.help.event-schedule",
            "/mob <mob> [amount]" to "admin.help.mob",
            "/structure [toggle|reset]" to "admin.help.structure",
            "/stacking [toggle]" to "admin.help.stacking",
            "/femmobs simulate [event] <name|all> <kit>" to "admin.help.simulate",
            "/villager" to "admin.help.villager",
            "/npc" to "admin.help.npc",
            "/dialog" to "admin.help.dialog",
            "/femmobs status" to "admin.help.status",
            "/femmobs fights [days]" to "admin.help.fights",
            "/femmobs cleanup" to "admin.help.cleanup",
            "/femmobs reload" to "admin.help.reload",
        ).forEach { (command, key) -> sender.sendMessage(Msg.commandText(command, key)) }
        return Command.SINGLE_SUCCESS
    }

    // ---------------------------------------------------------------- config

    private fun migrateConfigIfNeeded() {
        // contains(path, true) ignores the bundled defaults that reloadConfig() attaches.
        var changed = false
        // A config.yml without a version: an old one if it still has its mobs in it, else one written by hand for
        // the current layout (a server remaking its config). The old upgrades below would add the bundled content
        // back, so they only run for configs from before the content moved to folders (version 41).
        if (!config.contains("config-version", true)) {
            val old = config.contains("mobs", true) || config.contains("events", true)
            config.set("config-version", if (old) 0 else CONFIG_VERSION); changed = true
        }
        val oldVersion = config.getInt("config-version", 0)
        val legacy = oldVersion < FOLDERS_VERSION
        if (legacy && !config.contains("mobs", true) && !mobFolder.dir.exists()) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            copySection(bundled.getConfigurationSection("mobs")!!, config.createSection("mobs")); changed = true
        }
        if (legacy && addEventsIfMissing()) changed = true
        if (legacy && addVersion5Content()) changed = true
        // Version 10: only a 1-minute warning by default (the boss bar shows the time), to keep chat quiet.
        if (oldVersion in 1 until 10) config.getConfigurationSection("events")?.getKeys(false)?.forEach { key ->
            val path = "events.$key.warnings-seconds"
            val warnings = config.getLongList(path)
            if (warnings == listOf(300L, 60L) || warnings == listOf(600L, 300L, 60L)) { config.set(path, listOf(60)); changed = true }
        }
        // Version 11: bosses hit a bit harder (melee and ability damage), where still at the old defaults.
        if (oldVersion in 1 until 11) {
            var harder = false
            BOSS_DAMAGE_V11.forEach { (mob, change) ->
                val path = "mobs.$mob.attributes.attack-damage"
                if (config.contains(path, true) && config.getDouble(path) == change.first) {
                    config.set(path, change.second); changed = true; harder = true
                }
            }
            BOSS_ABILITY_DAMAGE_V11.groupBy { it.first }.forEach { (mob, rows) ->
                val path = "mobs.$mob.boss.abilities"
                val list = config.getMapList(path).map { LinkedHashMap(it.mapKeys { (key, _) -> key.toString() }) }
                var touched = false
                list.forEach { ability ->
                    val row = rows.firstOrNull { it.second == ability["type"]?.toString() && ability["damage"]?.toString()?.toDoubleOrNull() == it.third }
                    if (row != null) { ability["damage"] = row.fourth; touched = true }
                }
                if (touched) { config.set(path, list); changed = true; harder = true }
            }
            if (harder) logger.info("Bosses now hit a bit harder (config version 11).")
        }
        // Version 10 added no-spawn zones, with the server's spawn region as the default.
        if (oldVersion in 1 until 10 && !config.contains("no-spawn-zones", true)) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            copySection(bundled.getConfigurationSection("no-spawn-zones")!!, config.createSection("no-spawn-zones"))
            changed = true
            logger.info("Added no-spawn-zones to config.yml: event mobs stay out of spawn (-100..100) plus 16 blocks.")
        }
        // Version 12 added structure respawns and mob stacking.
        if (oldVersion in 1 until 12) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            for (section in listOf("structures", "mob-stacking")) if (!config.contains(section, true)) {
                copySection(bundled.getConfigurationSection(section)!!, config.createSection(section))
                config.setComments(section, bundled.getComments(section))
                changed = true
                logger.info("Added '$section' to config.yml (config version 12). Turn it off with $section.enabled: false.")
            }
        }
        // Version 13 added more structure types and turned temples and ancient cities on.
        if (oldVersion in 1 until 13 && config.contains("structures.types", true)) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            val from = bundled.getConfigurationSection("structures.types")!!
            val to = config.getConfigurationSection("structures.types")!!
            val added = from.getKeys(false).filter { !to.contains(it, true) }
            added.forEach { key ->
                copySection(from.getConfigurationSection(key)!!, to.createSection(key))
                from.getComments(key).takeIf { it.isNotEmpty() }?.let { to.setComments(key, it) }
            }
            val switchedOn = listOf("temple", "ancient_city").filter { config.contains("structures.types.$it.enabled", true) && !config.getBoolean("structures.types.$it.enabled") }
            switchedOn.forEach { config.set("structures.types.$it.enabled", true) }
            if (added.isNotEmpty() || switchedOn.isNotEmpty()) {
                changed = true
                logger.info("Structure respawns (config version 13): added ${added.joinToString(", ").ifEmpty { "nothing" }}; turned on ${switchedOn.joinToString(", ").ifEmpty { "nothing" }}.")
            }
        }
        // Version 14: bosses rebalanced for maxed netherite players (see BOSS_REBALANCE_V14).
        if (oldVersion in 1 until 14) {
            val notes = mutableListOf<String>()
            BOSS_HEALTH_V14.forEach { (mob, change) ->
                if (config.getDouble("mobs.$mob.attributes.max-health", -1.0) == change.first) {
                    config.set("mobs.$mob.attributes.max-health", change.second)
                    if (config.getDouble("mobs.$mob.health", -1.0) == change.first) config.set("mobs.$mob.health", change.second)
                    notes += "$mob ${change.first.toInt()} -> ${change.second.toInt()} HP"
                }
            }
            (BOSS_HEALTH_V14.keys + "dreadbound").forEach { mob ->
                if (config.contains("mobs.$mob", true) && !config.contains("mobs.$mob.smite-resistance", true)) config.set("mobs.$mob.smite-resistance", 0.5)
            }
            // Real netherite made two bosses four times tougher than the rest; the same look in dyed leather.
            for ((mob, color, oldArmor) in listOf(Triple("champion", "#3c3a3e", 4.0), Triple("molten_warden", "#3b2622", 6.0))) {
                var swapped = false
                for (slot in listOf("helmet", "chestplate", "leggings", "boots")) {
                    val path = "mobs.$mob.equipment.$slot"
                    val material = config.getString("$path.material") ?: continue
                    if (material.uppercase().startsWith("NETHERITE_")) {
                        config.set("$path.material", "LEATHER_" + material.uppercase().removePrefix("NETHERITE_"))
                        config.set("$path.color", color)
                        swapped = true
                    }
                }
                if (config.getDouble("mobs.$mob.attributes.armor", -1.0) == oldArmor) config.set("mobs.$mob.attributes.armor", 8.0)
                if (swapped) notes += "$mob wears dyed leather instead of netherite"
            }
            val championEffects = config.getMapList("mobs.champion.effects")
            if (championEffects.size == 1 && championEffects[0]["type"]?.toString()?.uppercase() == "RESISTANCE") {
                config.set("mobs.champion.effects", emptyList<Any>()); notes += "champion without Resistance"
            }
            if (config.getDouble("mobs.frost_jarl.attributes.armor", -1.0) == 10.0) { config.set("mobs.frost_jarl.attributes.armor", 4.0); notes += "frost_jarl armor 10 -> 4" }
            changed = true
            logger.info("Bosses rebalanced (config version 14): ${notes.joinToString(", ").ifEmpty { "kept your own values" }}; smite-resistance 0.5.")
        }
        // Version 15: boss ability damage skips armor (Protection still counts).
        if (oldVersion in 1 until 15 && !config.contains("boss-abilities-ignore-armor", true)) {
            config.set("boss-abilities-ignore-armor", true)
            config.setComments("boss-abilities-ignore-armor", BOSS_ABILITY_ARMOR_COMMENT)
            changed = true
            logger.info("Boss abilities now skip armor (boss-abilities-ignore-armor: true, config version 15).")
        }
        // Version 16: escorts were deadlier than the bosses they guard, and "easy" invasions weren't.
        if (oldVersion in 1 until 16) {
            val notes = mutableListOf<String>()
            if (config.getDouble("mobs.ravager.attributes.attack-damage", -1.0) == 8.5) {
                config.set("mobs.ravager.attributes.attack-damage", 5.0); notes += "ravager attack 8.5 -> 5"
            }
            var plain = false
            for (slot in listOf("helmet", "chestplate", "leggings", "boots")) {
                val path = "mobs.grunt.equipment.$slot.enchantments"
                val enchants = config.getConfigurationSection(path)
                if (enchants != null && enchants.getKeys(false) == setOf("protection") && enchants.getInt("protection") == 2) { config.set(path, null); plain = true }
            }
            if (plain) notes += "grunt armor without Protection II"
            fun roster(key: String) = config.getMapList("events.$key.roster").map { row -> row.entries.associate { it.key.toString() to it.value.toString() } }
            fun replaceRoster(key: String, old: List<Pair<String, Int>>, new: List<Pair<String, Int>>) {
                if (roster(key) == old.map { mapOf("profile" to it.first, "amount" to it.second.toString()) }) {
                    config.set("events.$key.roster", new.map { mapOf("profile" to it.first, "amount" to it.second) }); notes += "$key escort"
                }
            }
            replaceRoster("grunt_invasion", listOf("grunt" to 30), listOf("grunt" to 18))
            replaceRoster("champion_battle", listOf("ravager" to 4, "archer" to 4), listOf("ravager" to 2, "grunt" to 2, "archer" to 4))
            replaceRoster("molten_warden_battle", listOf("grunt" to 8, "ravager" to 2), listOf("grunt" to 9, "ravager" to 1))
            replaceRoster("storm_battle", listOf("ravager" to 4, "grunt" to 4), listOf("ravager" to 2, "grunt" to 6))
            if (config.getInt("events.invasion.mobs", -1) == 30) { config.set("events.invasion.mobs", 22); notes += "invasion 30 -> 22 mobs" }
            if (notes.isNotEmpty()) {
                changed = true
                logger.info("Escorts and invasions rebalanced (config version 16): ${notes.joinToString(", ")}.")
            }
        }
        // Version 17: the Dreadbound glows purple; water mobs and bats no longer stack.
        if (oldVersion in 1 until 17) {
            val notes = mutableListOf<String>()
            if (config.contains("mobs.dreadbound", true) && !config.contains("mobs.dreadbound.glowing", true)) {
                config.set("mobs.dreadbound.glowing", true)
                config.set("mobs.dreadbound.glow-color", "dark_purple")
                notes += "dreadbound glows purple"
            }
            val ignored = config.getStringList("mob-stacking.ignore-types")
            if (config.contains("mob-stacking.ignore-types", true)) {
                val missing = STACK_IGNORE_V17.filter { type -> ignored.none { it.equals(type, true) } }
                if (missing.isNotEmpty()) { config.set("mob-stacking.ignore-types", ignored + missing); notes += "no stacking for ${missing.joinToString(", ").lowercase()}" }
            }
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 17: ${notes.joinToString("; ")}.") }
        }
        // Version 18: every FemMobs mob glows in its own color, not just in events, so players can see what's left.
        if (oldVersion in 1 until 18) {
            val glowing = mapOf("grunt" to "gray", "archer" to "green", "ravager" to "red", "forsaken_guard" to "gold", "molten_spawn" to "red", "lost_soul" to "gray", "frost_wisp" to "aqua", "venom_spider" to "dark_green").filter { (mob, _) ->
                config.contains("mobs.$mob", true) && !config.contains("mobs.$mob.glowing", true)
            }
            glowing.forEach { (mob, color) ->
                config.set("mobs.$mob.glowing", true)
                if (!config.contains("mobs.$mob.glow-color", true)) config.set("mobs.$mob.glow-color", color)
            }
            if (glowing.isNotEmpty()) { changed = true; logger.info("These mobs now glow (config version 18): ${glowing.keys.joinToString(", ")}.") }
        }
        // Version 19: grunts hit softer and the Ravager Invasion is smaller.
        if (oldVersion in 1 until 19) {
            val notes = mutableListOf<String>()
            if (config.getDouble("mobs.grunt.attributes.attack-damage", -1.0) == 4.5) {
                config.set("mobs.grunt.attributes.attack-damage", 3.0); notes += "grunt attack 4.5 -> 3"
            }
            val ravagers = config.getMapList("events.ravager_invasion.roster")
            if (ravagers.size == 1 && ravagers[0]["profile"]?.toString() == "ravager" && ravagers[0]["amount"]?.toString() == "12") {
                config.set("events.ravager_invasion.roster", listOf(mapOf("profile" to "ravager", "amount" to 8))); notes += "ravager_invasion 12 -> 8 ravagers"
            }
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 19: ${notes.joinToString(", ")}.") }
        }
        // Version 20: Ravagers go down faster and hit a little softer; the Ravager Invasion brings some grunts.
        if (oldVersion in 1 until 20) {
            val notes = mutableListOf<String>()
            if (config.getDouble("mobs.ravager.attributes.max-health", -1.0) == 55.0) {
                config.set("mobs.ravager.attributes.max-health", 45.0)
                if (config.getDouble("mobs.ravager.health", -1.0) == 55.0) config.set("mobs.ravager.health", 45.0)
                notes += "ravager 55 -> 45 HP"
            }
            val axe = config.getConfigurationSection("mobs.ravager.equipment.main-hand.enchantments")
            if (axe != null && axe.getKeys(false) == setOf("sharpness") && axe.getInt("sharpness") == 2) {
                config.set("mobs.ravager.equipment.main-hand.enchantments", null); notes += "ravager axe without Sharpness II"
            }
            val roster = config.getMapList("events.ravager_invasion.roster")
            if (roster.size == 1 && roster[0]["profile"]?.toString() == "ravager" && roster[0]["amount"]?.toString() in setOf("8", "12")) {
                config.set("events.ravager_invasion.roster", listOf(mapOf("profile" to "ravager", "amount" to 8), mapOf("profile" to "grunt", "amount" to 2)))
                notes += "ravager_invasion 8 ravagers + 2 grunts"
            }
            val grunts = config.getMapList("events.grunt_invasion.roster")
            if (grunts.size == 1 && grunts[0]["profile"]?.toString() == "grunt" && grunts[0]["amount"]?.toString() in setOf("18", "30")) {
                config.set("events.grunt_invasion.roster", listOf(mapOf("profile" to "grunt", "amount" to 12))); notes += "grunt_invasion 12 grunts"
            }
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 20: ${notes.joinToString(", ")}.") }
        }
        // Version 21: events grow with the number of players fighting them.
        if (oldVersion in 1 until 21 && !config.contains("event-scaling", true)) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            copySection(bundled.getConfigurationSection("event-scaling")!!, config.createSection("event-scaling"))
            config.setComments("event-scaling", bundled.getComments("event-scaling"))
            changed = true
            logger.info("Added event-scaling (config version 21): events grow with the number of players fighting them.")
        }
        // Version 22: ocean monuments bring their elder guardians back.
        if (oldVersion in 1 until 22 && config.contains("structures.types", true) && !config.contains("structures.types.monument", true)) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            val to = config.getConfigurationSection("structures.types")!!
            copySection(bundled.getConfigurationSection("structures.types.monument")!!, to.createSection("monument"))
            changed = true
            logger.info("Added structure type 'monument' (config version 22): elder guardians come back to ocean monuments.")
        }
        // Version 23: difficulty labels in order (Easy < Medium < Hard < Boss), a softer Dreadbound, gentler group scaling.
        if (oldVersion in 1 until 23) {
            val notes = mutableListOf<String>()
            fun swap(path: String, old: Double, new: Double, note: String) {
                if (config.getDouble(path, -1.0) == old) { config.set(path, new); notes += note }
            }
            fun health(mob: String, old: Double, new: Double) {
                if (config.getDouble("mobs.$mob.attributes.max-health", -1.0) != old) return
                config.set("mobs.$mob.attributes.max-health", new)
                if (config.getDouble("mobs.$mob.health", -1.0) == old) config.set("mobs.$mob.health", new)
                notes += "$mob ${old.toInt()} -> ${new.toInt()} HP"
            }
            fun roster(event: String, old: List<Pair<String, Int>>, new: List<Pair<String, Int>>, note: String) {
                val now = config.getMapList("events.$event.roster").map { it["profile"]?.toString() to it["amount"]?.toString()?.toIntOrNull() }
                if (now != old) return
                config.set("events.$event.roster", new.map { mapOf("profile" to it.first, "amount" to it.second) }); notes += note
            }
            val effects = config.getMapList("mobs.dreadbound.effects")
            if (effects.size == 1 && effects[0]["type"]?.toString().equals("STRENGTH", true) && (effects[0]["amplifier"]?.toString() ?: "0") == "0") {
                config.set("mobs.dreadbound.effects", emptyList<Any>()); notes += "dreadbound without Strength I"
            }
            roster("dreadbound_battle", listOf("grunt" to 10, "archer" to 6, "ravager" to 4), listOf("grunt" to 5, "archer" to 4, "ravager" to 2),
                "dreadbound_battle escort 20 -> 11 mobs")
            if (config.getInt("events.invasion.mobs", -1) == 22) { config.set("events.invasion.mobs", 19); notes += "invasion 22 -> 19 mobs" }
            health("frost_jarl", 490.0, 430.0)
            health("hollow_reaper", 550.0, 600.0)
            health("cosmic_wraith", 590.0, 630.0)
            swap("mobs.venom_stalker.attributes.attack-damage", 10.0, 12.0, "venom_stalker attack 10 -> 12")
            // Event rewards climb with difficulty (Easy and Medium used to pay the same).
            fun rewards(event: String, oldEveryone: List<String>, oldTop: List<String>, everyone: List<String>, top: List<String>) {
                val at = "events.$event.rewards"
                if (config.getStringList("$at.everyone") != oldEveryone || config.getStringList("$at.top") != oldTop) return
                config.set("$at.everyone", everyone); config.set("$at.top", top); notes += "$event rewards"
            }
            val lowEveryone = listOf("give <player> minecraft:emerald 3", "xp add <player> 3 levels")
            val lowTop = listOf("give <player> minecraft:diamond 1")
            for (event in listOf("grunt_invasion", "archer_invasion")) rewards(event, lowEveryone, lowTop,
                listOf("give <player> minecraft:emerald 2", "xp add <player> 2 levels"), listOf("give <player> minecraft:emerald 4"))
            for (event in listOf("invasion", "ravager_invasion")) rewards(event, lowEveryone, lowTop,
                listOf("give <player> minecraft:emerald 4", "xp add <player> 3 levels"), lowTop)
            rewards("dreadbound_battle", listOf("give <player> minecraft:emerald 4", "xp add <player> 4 levels"),
                listOf("give <player> minecraft:diamond 1", "give <player> minecraft:golden_apple 1"),
                listOf("give <player> minecraft:emerald 6", "give <player> minecraft:diamond 1", "xp add <player> 4 levels"),
                listOf("give <player> minecraft:diamond 2", "give <player> minecraft:golden_apple 1"))
            swap("event-scaling.boss-health-per-player", 0.5, 0.4, "boss health +40% per extra player")
            swap("event-scaling.max-boss-health", 4.0, 3.0, "boss health at most 3x")
            swap("event-scaling.mobs-per-player", 0.25, 0.35, "mobs +35% per extra player")
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 23: ${notes.joinToString(", ")}.") }
        }
        // Version 24: grunts winnable in iron, the loot rule, and bosses tuned for two maxed players (simulated).
        if (oldVersion in 1 until 24) {
            val notes = mutableListOf<String>()
            fun swap(path: String, old: Double, new: Double, note: String) {
                if (config.getDouble(path, -1.0) == old) { config.set(path, new); notes += note }
            }
            fun health(mob: String, old: Double, new: Double) {
                if (config.getDouble("mobs.$mob.attributes.max-health", -1.0) != old) return
                config.set("mobs.$mob.attributes.max-health", new)
                if (config.getDouble("mobs.$mob.health", -1.0) == old) config.set("mobs.$mob.health", new)
                notes += "$mob ${old.toInt()} -> ${new.toInt()} HP"
            }
            fun roster(event: String, old: List<Pair<String, Int>>, new: List<Pair<String, Int>>, note: String) {
                val now = config.getMapList("events.$event.roster").map { it["profile"]?.toString() to it["amount"]?.toString()?.toIntOrNull() }
                if (now != old) return
                config.set("events.$event.roster", new.map { mapOf("profile" to it.first, "amount" to it.second) }); notes += note
            }
            for (old in listOf(12, 10)) roster("grunt_invasion", listOf("grunt" to old), listOf("grunt" to 8), "grunt_invasion $old -> 8 grunts")
            // Grunts: winnable for iron players (no Sharpness II, base attack 2, chainmail instead of iron).
            swap("mobs.grunt.attributes.attack-damage", 3.0, 2.0, "grunt attack 3 -> 2")
            val sword = config.getConfigurationSection("mobs.grunt.equipment.main-hand.enchantments")
            if (sword != null && sword.getKeys(false) == setOf("sharpness") && sword.getInt("sharpness") == 2) {
                config.set("mobs.grunt.equipment.main-hand.enchantments", null); notes += "grunt sword without Sharpness II"
            }
            val pieces = listOf("helmet", "chestplate", "leggings", "boots")
            if (pieces.all { config.getString("mobs.grunt.equipment.$it.material").equals("IRON_${it.uppercase()}", true) }) {
                pieces.forEach { config.set("mobs.grunt.equipment.$it.material", "CHAINMAIL_${it.uppercase()}") }; notes += "grunt in chainmail"
            }
            if (!config.contains("boss-loot", true)) {
                val bundled = YamlConfiguration()
                loadBundledConfig(bundled)
                copySection(bundled.getConfigurationSection("boss-loot")!!, config.createSection("boss-loot"))
                config.setComments("boss-loot", bundled.getComments("boss-loot"))
                notes += "boss loot goes to the top damage dealer (boss-loot)"
            }
            // Bosses: a slight challenge for two maxed netherite players, too much for one.
            for ((mob, hp, attack) in listOf(
                Triple("molten_warden", 590.0 to 700.0, 10.5 to 12.0), Triple("frost_jarl", 430.0 to 520.0, 9.0 to 10.0),
                Triple("champion", 550.0 to 780.0, 12.0 to 15.0), Triple("cosmic_wraith", 630.0 to 880.0, 9.0 to 11.5),
                Triple("venom_stalker", 620.0 to 870.0, 12.0 to 15.0), Triple("hollow_reaper", 600.0 to 860.0, 14.5 to 18.0),
            )) {
                health(mob, hp.first, hp.second)
                swap("mobs.$mob.attributes.attack-damage", attack.first, attack.second, "$mob attack ${attack.first} -> ${attack.second}")
            }
            // Hard: a slight challenge for one maxed player; Medium: beatable.
            roster("dreadbound_battle", listOf("grunt" to 5, "archer" to 4, "ravager" to 2), listOf("grunt" to 5, "archer" to 4, "ravager" to 1),
                "dreadbound_battle 2 -> 1 ravager")
            if (config.getInt("events.invasion.mobs", -1) == 19) { config.set("events.invasion.mobs", 16); notes += "invasion 19 -> 16 mobs" }
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 24: ${notes.joinToString(", ")}.") }
        }
        // Version 25 (second simulation round): Frost Jarl and Storm Ronin were too easy for two players, the
        // Cosmic Wraith and Venom Stalker a little; the Dreadbound Assault was a bit under "slight challenge".
        if (oldVersion in 1 until 25) {
            val notes = mutableListOf<String>()
            fun health(mob: String, old: Double, new: Double) {
                if (config.getDouble("mobs.$mob.attributes.max-health", -1.0) != old) return
                config.set("mobs.$mob.attributes.max-health", new)
                if (config.getDouble("mobs.$mob.health", -1.0) == old) config.set("mobs.$mob.health", new)
                notes += "$mob ${old.toInt()} -> ${new.toInt()} HP"
            }
            fun attack(mob: String, old: Double, new: Double) {
                val path = "mobs.$mob.attributes.attack-damage"
                if (config.getDouble(path, -1.0) == old) { config.set(path, new); notes += "$mob attack $old -> $new" }
            }
            health("frost_jarl", 520.0, 600.0); attack("frost_jarl", 10.0, 11.0)
            health("storm_ronin", 520.0, 600.0); attack("storm_ronin", 9.0, 10.0)
            health("cosmic_wraith", 880.0, 940.0)
            health("venom_stalker", 870.0, 930.0)
            val escort = config.getMapList("events.dreadbound_battle.roster").map { it["profile"]?.toString() to it["amount"]?.toString()?.toIntOrNull() }
            if (escort == listOf("grunt" to 5, "archer" to 4, "ravager" to 1)) {
                config.set("events.dreadbound_battle.roster", listOf(mapOf("profile" to "grunt", "amount" to 6),
                    mapOf("profile" to "archer", "amount" to 5), mapOf("profile" to "ravager", "amount" to 1)))
                notes += "dreadbound_battle escort 6 grunts, 5 archers, 1 ravager"
            }
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 25: ${notes.joinToString(", ")}.") }
        }
        // Version 26: fight reports from real events.
        if (oldVersion in 1 until 26 && !config.contains("fight-reports", true)) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            copySection(bundled.getConfigurationSection("fight-reports")!!, config.createSection("fight-reports"))
            config.setComments("fight-reports", bundled.getComments("fight-reports"))
            changed = true
            logger.info("Added fight-reports (config version 26): real events are saved to plugins/FemMobs/fights/, players anonymous.")
        }
        // Version 27 (third simulation round): Frost Jarl, Storm Ronin and Molten Warden still too easy for two
        // players; the Ravager Invasion a bit much for diamond players.
        if (oldVersion in 1 until 27) {
            val notes = mutableListOf<String>()
            fun health(mob: String, old: Double, new: Double) {
                if (config.getDouble("mobs.$mob.attributes.max-health", -1.0) != old) return
                config.set("mobs.$mob.attributes.max-health", new)
                if (config.getDouble("mobs.$mob.health", -1.0) == old) config.set("mobs.$mob.health", new)
                notes += "$mob ${old.toInt()} -> ${new.toInt()} HP"
            }
            fun attack(mob: String, old: Double, new: Double) {
                val path = "mobs.$mob.attributes.attack-damage"
                if (config.getDouble(path, -1.0) == old) { config.set(path, new); notes += "$mob attack $old -> $new" }
            }
            health("frost_jarl", 600.0, 720.0); attack("frost_jarl", 11.0, 12.5)
            health("storm_ronin", 600.0, 720.0); attack("storm_ronin", 10.0, 11.5)
            health("molten_warden", 700.0, 760.0)
            val roster = config.getMapList("events.ravager_invasion.roster").map { it["profile"]?.toString() to it["amount"]?.toString()?.toIntOrNull() }
            if (roster == listOf("ravager" to 8, "grunt" to 2)) {
                config.set("events.ravager_invasion.roster", listOf(mapOf("profile" to "ravager", "amount" to 7), mapOf("profile" to "grunt", "amount" to 2)))
                notes += "ravager_invasion 8 -> 7 ravagers"
            }
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 27: ${notes.joinToString(", ")}.") }
        }
        // Version 28: silverfish and endermites never stack, so XP farms can sweep several at once again.
        if (oldVersion in 1 until 28 && config.contains("mob-stacking.ignore-types", true)) {
            val ignored = config.getStringList("mob-stacking.ignore-types")
            val added = listOf("SILVERFISH", "ENDERMITE").filter { type -> ignored.none { it.equals(type, true) } }
            if (added.isNotEmpty()) {
                config.set("mob-stacking.ignore-types", ignored + added)
                changed = true
                logger.info("Config version 28: ${added.joinToString(", ").lowercase()} no longer stack (mob-stacking.ignore-types).")
            }
        }
        // Version 29: structure mobs no longer glow through walls.
        if (oldVersion in 1 until 29 && config.contains("structures", true) && !config.contains("structures.glowing", true)) {
            config.set("structures.glowing", false)
            config.setComments("structures.glowing", listOf("false: structure mobs never glow, even FemMobs mobs that glow in events (it would show them through walls)."))
            changed = true
            logger.info("Config version 29: structure mobs no longer glow (structures.glowing: false).")
        }
        // Version 29: woodland mansions keep to their own illagers (no Forsaken Grunts).
        if (oldVersion in 1 until 29) {
            val path = "structures.types.mansion.mobs"
            val mobs = config.getConfigurationSection(path)
            if (mobs != null && mobs.getKeys(false) == setOf("vindicator", "pillager", "evoker", "grunt") && mobs.getInt("grunt") == 2) {
                config.set("$path.grunt", null)
                changed = true
                logger.info("Config version 29: no more Forsaken Grunts in woodland mansions.")
            }
        }
        // Version 30: structure respawns bring back vanilla mobs only (no FemMobs mobs by default), including the
        // ones vanilla never returns (mansion illagers, elder guardians, shulkers, piglin brutes). A type is
        // replaced only while its mobs are still an old default.
        if (oldVersion in 1 until 30 && config.contains("structures.types", true)) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            val from = bundled.getConfigurationSection("structures.types")!!
            val to = config.getConfigurationSection("structures.types")!!
            val oldDefaults = mapOf(
                "mansion" to listOf(mapOf("vindicator" to 5, "pillager" to 3, "evoker" to 1, "grunt" to 2), mapOf("vindicator" to 5, "pillager" to 3, "evoker" to 1)),
                "stronghold" to listOf(mapOf("zombie" to 3, "skeleton" to 3, "grunt" to 3, "archer" to 2, "dreadbound" to 1)),
                "temple" to listOf(mapOf("husk" to 3, "skeleton" to 2, "grunt" to 2)),
                "ancient_city" to listOf(mapOf("skeleton" to 3, "stray" to 2, "archer" to 2, "dreadbound" to 1)),
                "igloo" to listOf(mapOf("stray" to 3, "frost_wisp" to 1)),
                "mineshaft" to listOf(mapOf("zombie" to 3, "skeleton" to 2, "cave_spider" to 2, "grunt" to 2, "venom_spider" to 1)),
                "trail_ruins" to listOf(mapOf("husk" to 3, "skeleton" to 2, "grunt" to 2)),
                "shipwreck" to listOf(mapOf("drowned" to 3, "skeleton" to 2)),
                "ruined_portal" to listOf(mapOf("zombified_piglin" to 2, "piglin" to 2, "grunt" to 1)),
                "end_city" to listOf(mapOf("enderman" to 3, "cosmic_shade" to 2, "archer" to 2)),
            )
            val replaced = mutableListOf<String>()
            val kept = mutableListOf<String>()
            for ((key, olds) in oldDefaults) {
                val mobs = to.getConfigurationSection("$key.mobs") ?: continue
                val now = mobs.getKeys(false).associateWith { mobs.getInt(it) }
                if (now in olds) {
                    to.set(key, null)
                    copySection(from.getConfigurationSection(key)!!, to.createSection(key))
                    replaced += key
                } else kept += key
            }
            if (!to.contains("bastion", true)) {
                copySection(from.getConfigurationSection("bastion")!!, to.createSection("bastion"))
                replaced += "bastion (new)"
            }
            if (replaced.isNotEmpty()) {
                config.setComments("structures.types", bundled.getComments("structures.types"))
                changed = true
                logger.info("Config version 30: structure respawns now bring back vanilla mobs only (no FemMobs mobs by default). " +
                    "Updated: ${replaced.joinToString(", ")}" + if (kept.isEmpty()) "." else "; kept your own: ${kept.joinToString(", ")}.")
            }
        }
        // Version 31: every boss summons waves of its own minions at 75%, 50% and 25% health (before, some only
        // summoned below 30-40% and the Storm Ronin never), and boss battle escorts match their boss. A boss or
        // escort is changed only while it's still the old default; the new minion profiles came in above.
        if (oldVersion in 1 until 31) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            val notes = mutableListOf<String>()
            fun isSummon(row: Map<*, *>) = row["type"]?.toString().equals("summon", true)
            for ((boss, old) in BOSS_SUMMON_V30) {
                val path = "mobs.$boss.boss.abilities"
                if (!config.contains(path, true)) continue
                val rows = config.getMapList(path)
                val summons = rows.filter(::isSummon)
                val stillDefault = if (old == null) summons.isEmpty() else summons.size == 1 && summons[0]["at-health"] == null &&
                    summons[0]["summon"]?.toString() == old.first && summons[0]["below-health"]?.toString()?.toDoubleOrNull() == old.second
                if (!stillDefault) continue
                config.set(path, rows.filterNot(::isSummon) + bundled.getMapList(path).filter(::isSummon))
                notes += "$boss waves"
            }
            for ((event, old) in BOSS_ESCORT_V30) {
                val path = "events.$event.roster"
                val now = config.getMapList(path).map { it["profile"]?.toString() to it["amount"]?.toString()?.toIntOrNull() }
                if (now != old) continue
                config.set(path, bundled.getMapList(path))
                notes += "$event escort"
            }
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 31: themed boss minions and summon waves at 75/50/25% health: ${notes.joinToString(", ")}.") }
        }
        // Version 32: boss minions toned down to about a Forsaken Grunt (damage, armor, no stacked poison, fire or
        // invisibility, no zombie reinforcements), smaller waves at least 10 s apart, escorts of 8, and boss battles
        // add 20% escort per extra player instead of 35%. Version 31 was never released (only the test server ran
        // it), so a config at 31 gets its version 31 minions, waves and escorts replaced whole.
        if (oldVersion in 1 until 32) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            val notes = mutableListOf<String>()
            if (oldVersion == 31) {
                for (key in MINIONS_V31) if (config.contains("mobs.$key", true)) {
                    config.set("mobs.$key", null)
                    copySection(bundled.getConfigurationSection("mobs.$key")!!, config.createSection("mobs.$key"))
                }
                fun isSummon(row: Map<*, *>) = row["type"]?.toString().equals("summon", true)
                for (boss in BOSS_SUMMON_V30.keys) {
                    val path = "mobs.$boss.boss.abilities"
                    if (config.contains(path, true)) config.set(path, config.getMapList(path).filterNot(::isSummon) + bundled.getMapList(path).filter(::isSummon))
                }
                for (event in BOSS_ESCORT_V30.keys) if (config.contains("events.$event", true)) config.set("events.$event.roster", bundled.getMapList("events.$event.roster"))
                notes += "version 31 minions, waves and escorts"
            }
            fun swap(path: String, old: Any, new: Any) {
                if (config.contains(path, true) && config.get(path).toString() == old.toString()) { config.set(path, new); notes += path.removePrefix("mobs.") }
            }
            swap("mobs.forsaken_guard.attributes.attack-damage", 4.0, 2.0)
            swap("mobs.forsaken_guard.equipment.chestplate.material", "IRON_CHESTPLATE", "LEATHER_CHESTPLATE")
            if (config.getString("mobs.forsaken_guard.equipment.chestplate.material") == "LEATHER_CHESTPLATE" && !config.contains("mobs.forsaken_guard.equipment.chestplate.color", true)) {
                config.set("mobs.forsaken_guard.equipment.chestplate.color", "#3c3a3e")
                config.createSection("mobs.forsaken_guard.equipment.chestplate.trim", mapOf("material" to "gold", "pattern" to "sentry"))
            }
            if (config.contains("mobs.forsaken_guard", true) && !config.contains("mobs.forsaken_guard.attributes.spawn-reinforcements", true))
                config.set("mobs.forsaken_guard.attributes.spawn-reinforcements", 0.0)
            swap("mobs.cosmic_shade.attributes.attack-damage", 5.0, 3.0)
            val shadeEffects = config.getMapList("mobs.cosmic_shade.effects")
            if (shadeEffects.size == 1 && shadeEffects[0]["type"]?.toString().equals("INVISIBILITY", true)) {
                config.set("mobs.cosmic_shade.effects", emptyList<Any>()); notes += "cosmic_shade visible"
            }
            swap("mobs.molten_spawn.slime-size", 2, 3)
            swap("mobs.molten_spawn.attributes.max-health", 16.0, 22.0)
            swap("mobs.molten_spawn.health", 16.0, 22.0)
            swap("mobs.venom_spider.attributes.max-health", 12.0, 16.0)
            swap("mobs.venom_spider.health", 12.0, 16.0)
            for (event in BOSS_ESCORT_V30.keys) {
                if (config.contains("events.$event", true) && !config.contains("events.$event.mobs-per-player", true)) config.set("events.$event.mobs-per-player", 0.2)
            }
            notes += "boss battles mobs-per-player 0.2"
            changed = true
            logger.info("Config version 32: gentler boss minions and waves: ${notes.joinToString(", ")}.")
        }
        // Version 33: farm animals no longer stack (players couldn't breed a "x4 Cow"); old animal stacks split up.
        if (oldVersion in 1 until 33 && config.contains("mob-stacking", true) && !config.contains("mob-stacking.stack-animals", true)) {
            config.set("mob-stacking.stack-animals", false)
            config.setComments("mob-stacking.stack-animals", listOf(
                "false: farm animals (cows, sheep, pigs, chickens, horses, ... anything that breeds) never stack, so players",
                "can breed them; animal stacks made before this split up again near players or when right-clicked."))
            changed = true
            logger.info("Config version 33: farm animals no longer stack (mob-stacking.stack-animals: false); existing animal stacks split up.")
        }
        // Version 34: about a third of scheduled events are boss battles (was a fifth), taken mostly from the easy
        // invasions, and platinum (the boss-only currency) goes to every helper, not only the winner. Each chance
        // changes only while it's still the old default.
        if (oldVersion in 1 until 34) {
            val notes = mutableListOf<String>()
            for ((event, change) in SCHEDULE_V34) {
                val path = "event-schedule.events.$event"
                if (config.contains(path, true) && config.getInt(path) == change.first) { config.set(path, change.second); notes += "$event ${change.first} -> ${change.second}" }
            }
            if (config.contains("boss-loot", true) && !config.contains("boss-loot.shared-items", true)) {
                config.set("boss-loot.shared-items", listOf("platinum_nugget"))
                config.set("boss-loot.shared-min-damage", 10)
                config.setComments("boss-loot.shared-items", listOf(
                    "FemItems items every helper gets, not only the winner: each player who did at least shared-min-damage % of the",
                    "boss's damage gets the same amount the boss dropped, straight into their inventory. [] = the winner gets everything."))
                notes += "boss-loot.shared-items [platinum_nugget]"
            }
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 34: ${notes.joinToString(", ")}.") }
        }
        // Version 35: custom looks (resource pack models and worn textures) for the event mobs, bosses and minions.
        // A slot gets them only while it still holds the bundled material. Looks stay off on an existing server until
        // the resource pack with the femmobs: content pack is uploaded (mob-looks.enabled), or players would see
        // missing-texture cubes.
        if (oldVersion in 1 until 35) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            val added = mutableListOf<String>()
            bundled.getConfigurationSection("mobs")?.getKeys(false)?.forEach { mob ->
                bundled.getConfigurationSection("mobs.$mob.equipment")?.getKeys(false)?.forEach { slot ->
                    val path = "mobs.$mob.equipment.$slot"
                    val material = config.getString("$path.material") ?: return@forEach
                    if (!material.equals(bundled.getString("$path.material"), true)) return@forEach
                    var any = false
                    for (option in listOf("model", "worn")) {
                        val value = bundled.getString("$path.$option") ?: continue
                        if (config.contains("$path.$option", true)) continue
                        config.set("$path.$option", value); any = true
                    }
                    if (any) added += "$mob.$slot"
                }
            }
            if (!config.contains("mob-looks", true)) {
                config.set("mob-looks.enabled", false)
                config.setComments("mob-looks", bundled.getComments("mob-looks"))
                config.setComments("mob-looks.enabled", listOf("Turned off by the upgrade: set true once the resource pack with the femmobs: looks is live."))
            }
            changed = true
            logger.info("Config version 35: custom looks for ${added.size} mob slots; mob-looks.enabled is ${config.getBoolean("mob-looks.enabled")}" +
                " (needs the FemItems resource pack with the femmobs: content pack).")
        }
        // Version 36: the Champion holds the Champion's Greatsword (a FemItems item it also drops) instead of the old
        // Champion Blade look, which is gone from the femmobs: content pack.
        if (oldVersion in 1 until 36) {
            val path = "mobs.champion.equipment.main-hand.model"
            if (config.getString(path) == "femmobs:champion_blade") {
                config.set(path, "custom:champion_greatsword")
                changed = true
                logger.info("Config version 36: the Champion now holds custom:champion_greatsword.")
            }
        }
        // Version 37 (from the first two weeks of fight reports: 30 of 32 boss fights won, the Frost Jarl and Molten
        // Warden never killed anyone, the Dreadbound was always soloed): stronger bosses, more health per extra
        // player, platinum split by damage share, and no building near a boss. Each value changes only while it's
        // still the old default.
        if (oldVersion in 1 until 37) {
            val notes = mutableListOf<String>()
            for ((mob, change) in BOSS_STATS_V37) {
                val (oldHealth, newHealth, oldAttack, newAttack) = change
                val base = "mobs.$mob.attributes"
                if (config.contains("$base.max-health", true) && config.getDouble("$base.max-health") == oldHealth && oldHealth != newHealth) {
                    config.set("$base.max-health", newHealth); notes += "$mob health $oldHealth -> $newHealth"
                }
                if (config.contains("$base.attack-damage", true) && config.getDouble("$base.attack-damage") == oldAttack && oldAttack != newAttack) {
                    config.set("$base.attack-damage", newAttack); notes += "$mob attack $oldAttack -> $newAttack"
                }
            }
            if (config.getDouble("event-scaling.boss-health-per-player") == 0.4) { config.set("event-scaling.boss-health-per-player", 0.55); notes += "boss-health-per-player 0.4 -> 0.55" }
            if (config.getDouble("event-scaling.max-boss-health") == 3.0) { config.set("event-scaling.max-boss-health", 3.5); notes += "max-boss-health 3.0 -> 3.5" }
            if (config.contains("boss-loot", true)) {
                val bundled = YamlConfiguration()
                loadBundledConfig(bundled)
                for (key in listOf("shared-helper-bonus", "no-building-radius")) {
                    if (config.contains("boss-loot.$key", true)) continue
                    config.set("boss-loot.$key", bundled.get("boss-loot.$key"))
                    config.setComments("boss-loot.$key", bundled.getComments("boss-loot.$key"))
                    notes += "boss-loot.$key"
                }
                // The shared items are split by damage share now: the old comment said everyone gets the same amount.
                config.setComments("boss-loot.shared-items", bundled.getComments("boss-loot.shared-items"))
            }
            if (notes.isNotEmpty()) { changed = true; logger.info("Config version 37: ${notes.joinToString(", ")}.") }
        }
        // Arenas (fixed-spot wave campaigns) were removed in 2.0.0; server events replace them.
        if (config.contains("arenas", true) || config.contains("arena", true)) {
            config.set("arenas", null)
            config.set("arena", null)
            changed = true
            logger.info("Removed the old 'arenas' section from config.yml: arenas were replaced by server events in FemMobs 2.0.0.")
        }
        // Version 41: mob profiles and events move to the mobs/ and events/ folders, one file per theme, so a server
        // can swap the content without touching its settings. config.yml is backed up first.
        if (legacy && (config.contains("mobs", true) || config.contains("events", true))) {
            val backup = File(dataFolder, "config-before-folders.yml")
            if (!backup.exists()) runCatching { File(dataFolder, "config.yml").copyTo(backup) }
            val mobs = config.getConfigurationSection("mobs")?.let { mobFolder.importFrom(it) } ?: 0
            val events = config.getConfigurationSection("events")?.let { eventFolder.importFrom(it) } ?: 0
            config.set("mobs", null)
            config.set("events", null)
            changed = true
            logger.info("Moved $mobs mob profiles to mobs/ and $events events to events/ (config version 41). The old config.yml is saved as ${backup.name}.")
        }
        // Version 42: quest NPCs get a protected spot around them.
        if (oldVersion in 1 until 42) {
            val bundled = YamlConfiguration()
            loadBundledConfig(bundled)
            for (key in listOf("npcs.protect-radius", "npcs.protect-from-mobs")) {
                if (config.contains(key, true)) continue
                config.set(key, bundled.get(key))
                config.setComments(key, bundled.getComments(key))
                changed = true
            }
            logger.info("Config version 42: blocks around quest NPCs are protected (npcs.protect-radius).")
        }
        if (config.getInt("config-version", 0) < CONFIG_VERSION) { config.set("config-version", CONFIG_VERSION); changed = true }
        if (changed) saveConfigFile()
    }

    /** The jar's config.yml with the bundled mob profiles and events under `mobs:` and `events:`, as old upgrades expect. */
    private fun loadBundledConfig(into: YamlConfiguration) {
        getResource("config.yml")!!.bufferedReader().use { into.load(it) }
        copySection(mobFolder.bundled(), into.createSection("mobs"))
        copySection(eventFolder.bundled(), into.createSection("events"))
    }

    /** Version 4 added server events; older configs get the bundled example event. Returns true if it changed anything. */
    private fun addEventsIfMissing(): Boolean {
        if (config.contains("events", true)) return false
        val bundled = YamlConfiguration()
        loadBundledConfig(bundled)
        if (!config.contains("max-event-radius", true)) config.set("max-event-radius", 200)
        copySection(bundled.getConfigurationSection("events")!!, config.createSection("events"))
        config.set("config-version", 4)
        logger.info("Added the example server event 'invasion' to config.yml (config version 4).")
        return true
    }

    /**
     * Versions 5 and 6 added bosses and the event schedule. Adds bundled mob profiles and events whose names
     * don't exist yet, the disabled `event-schedule` section and chances for new scheduled events, and the
     * health-bar `boss` section to the Dreadbound and Champion if they have none. Nothing else that already
     * exists is changed. Runs once per version.
     */
    private fun addVersion5Content(): Boolean {
        if (config.getInt("config-version", 0) >= FOLDERS_VERSION) return false
        val bundled = YamlConfiguration()
        loadBundledConfig(bundled)
        val added = mutableListOf<String>()
        for (sectionName in listOf("mobs", "events")) {
            val from = bundled.getConfigurationSection(sectionName) ?: continue
            val to = config.getConfigurationSection(sectionName) ?: config.createSection(sectionName)
            from.getKeys(false).filter { !to.contains(it, true) }.forEach { key ->
                copySection(from.getConfigurationSection(key)!!, to.createSection(key))
                added += "$sectionName.$key"
            }
        }
        if (!config.contains("event-schedule", true)) {
            copySection(bundled.getConfigurationSection("event-schedule")!!, config.createSection("event-schedule"))
            added += "event-schedule (disabled)"
        } else {
            val weights = config.getConfigurationSection("event-schedule.events") ?: config.createSection("event-schedule.events")
            bundled.getConfigurationSection("event-schedule.events")?.getKeys(false)
                ?.filter { it in NEW_SCHEDULED_EVENTS && !weights.contains(it, true) }
                ?.forEach { key -> weights.set(key, bundled.getInt("event-schedule.events.$key")); added += "event-schedule.events.$key" }
        }
        if (config.getInt("config-version", 0) < 7) upgradeToVersion7(bundled, added)
        if (config.getInt("config-version", 0) < 8) softenAbilities(added)
        if (config.getInt("config-version", 0) < 9) upgradeToVersion9(bundled, added)
        for (key in listOf("dreadbound", "champion")) {
            val profile = config.getConfigurationSection("mobs.$key") ?: continue
            val bossSection = bundled.getConfigurationSection("mobs.$key.boss") ?: continue
            if (!profile.contains("boss", true)) {
                copySection(bossSection, profile.createSection("boss"))
                added += "mobs.$key.boss (health bar)"
            }
        }
        // Version 38: player-style bodies (off until the resource pack has the skins) and auras for the mobs that
        // can't have one. Only added where a profile doesn't set them already.
        if (config.getInt("config-version", 0) < 38) {
            if (!config.contains("mob-bodies.enabled", true)) { config.set("mob-bodies.enabled", false); added += "mob-bodies (off)" }
            var bodies = 0
            var auras = 0
            bundled.getConfigurationSection("mobs")?.getKeys(false)?.forEach { key ->
                val profile = config.getConfigurationSection("mobs.$key") ?: return@forEach
                if (bundled.contains("mobs.$key.body") && !profile.contains("body", true)) {
                    for (option in listOf("body", "body-slim", "body-scale")) bundled.get("mobs.$key.$option")?.let { profile.set(option, it) }
                    bodies++
                }
                val aura = bundled.getConfigurationSection("mobs.$key.aura")
                if (aura != null && !profile.contains("aura", true)) { copySection(aura, profile.createSection("aura")); auras++ }
            }
            if (bodies > 0) added += "$bodies mob bodies"
            if (auras > 0) added += "$auras mob auras"
        }
        // Version 40: a few FemMobs minions in the structures they suit. A type's mobs change only while they're
        // exactly the old bundled roster.
        if (config.getInt("config-version", 0) < 40) {
            var changed = 0
            for ((type, old) in STRUCTURE_MOBS_V39) {
                val path = "structures.types.$type.mobs"
                val section = config.getConfigurationSection(path) ?: continue
                val current = section.getKeys(false).associateWith { section.getInt(it) }
                val new = bundled.getConfigurationSection(path) ?: continue
                if (current != old) continue
                config.set(path, null)
                new.getKeys(false).forEach { config.set("$path.$it", new.getInt(it)) }
                changed++
            }
            if (changed > 0) added += "FemMobs minions in $changed structure type(s)"
        }
        // Version 39: scheduled bosses open a boss arena instead of a battle out in the world. A battle's chance
        // goes to 0 only while it's still the old default (5); boss-arenas is added when missing.
        if (config.getInt("config-version", 0) < 39 && config.contains("event-schedule", true)) {
            var zeroed = 0
            for (key in SCHEDULED_BOSS_BATTLES) {
                val path = "event-schedule.events.$key"
                if (config.contains(path, true) && config.getInt(path) == 5) { config.set(path, 0); zeroed++ }
            }
            if (zeroed > 0) {
                added += "$zeroed scheduled boss battles set to 0"
                config.setComments("event-schedule.events", bundled.getComments("event-schedule.events"))
            }
            if (!config.contains("event-schedule.boss-arenas", true)) {
                copySection(bundled.getConfigurationSection("event-schedule.boss-arenas")!!, config.createSection("event-schedule.boss-arenas"))
                config.setComments("event-schedule.boss-arenas", bundled.getComments("event-schedule.boss-arenas"))
                added += "event-schedule.boss-arenas"
            }
        }
        config.set("config-version", FOLDERS_VERSION - 1)
        logger.info("Updated config to version ${FOLDERS_VERSION - 1}. Added: ${added.joinToString(", ").ifEmpty { "nothing new" }}.")
        return true
    }

    /**
     * Version 7: XP for the bundled mobs, participation rewards for the bundled events, bigger boss escorts,
     * and an hourly schedule. Only fills in what's missing, or replaces values still at their old defaults.
     */
    private fun upgradeToVersion7(bundled: YamlConfiguration, added: MutableList<String>) {
        bundled.getConfigurationSection("mobs")?.getKeys(false)?.forEach { key ->
            val profile = config.getConfigurationSection("mobs.$key") ?: return@forEach
            if (!profile.contains("xp", true) && bundled.contains("mobs.$key.xp")) {
                profile.set("xp", bundled.getInt("mobs.$key.xp")); added += "mobs.$key.xp"
            }
        }
        bundled.getConfigurationSection("events")?.getKeys(false)?.forEach { key ->
            val event = config.getConfigurationSection("events.$key") ?: return@forEach
            val bundledRewards = bundled.getConfigurationSection("events.$key.rewards")
            if (!event.contains("rewards", true) && bundledRewards != null) {
                copySection(bundledRewards, event.createSection("rewards")); added += "events.$key.rewards"
            }
            OLD_BOSS_ESCORTS[key]?.let { oldRoster ->
                val current = event.getMapList("roster").map { row -> row.entries.associate { it.key.toString() to it.value.toString() } }
                if (current == oldRoster) {
                    event.set("roster", bundled.getMapList("events.$key.roster")); added += "events.$key.roster (bigger escort)"
                }
            }
        }
        if (config.getLong("event-schedule.every-minutes", -1) == 180L && config.getLong("event-schedule.random-minutes", -1) == 30L) {
            config.set("event-schedule.every-minutes", 60)
            config.set("event-schedule.random-minutes", 10)
            added += "event-schedule every 60 minutes"
        }
    }

    /**
     * Version 9: difficulty tiers. The Dreadbound becomes an elite mob leading the hard "Dreadbound Assault"
     * instead of a mini-boss, the Champion becomes a full boss, the Forsaken Invasion loses its Dreadbound, and
     * boss schedule chances even out. Each part only applies where the old defaults are still in place.
     */
    private fun upgradeToVersion9(bundled: YamlConfiguration, added: MutableList<String>) {
        val dreadboundBoss = config.getConfigurationSection("mobs.dreadbound.boss")
        if (dreadboundBoss != null && dreadboundBoss.getMapList("abilities").isEmpty()) {
            config.set("mobs.dreadbound.boss", null); added += "mobs.dreadbound (elite mob, no boss bar)"
        }
        val champion = config.getConfigurationSection("mobs.champion")
        if (champion != null && config.getMapList("mobs.champion.boss.abilities").isEmpty()) {
            config.set("mobs.champion", null)
            copySection(bundled.getConfigurationSection("mobs.champion")!!, config.createSection("mobs.champion"))
            added += "mobs.champion (reworked as a boss)"
        }
        if (config.getString("events.invasion.boss") == "dreadbound") {
            config.set("events.invasion.boss", "none"); added += "events.invasion without the Dreadbound"
        }
        fun replaceEventIf(key: String, oldRoster: List<Map<String, String>>) {
            val current = config.getMapList("events.$key.roster").map { row -> row.entries.associate { it.key.toString() to it.value.toString() } }
            if (config.contains("events.$key", true) && current == oldRoster) {
                config.set("events.$key", null)
                copySection(bundled.getConfigurationSection("events.$key")!!, config.createSection("events.$key"))
                added += "events.$key (reworked)"
            }
        }
        replaceEventIf("dreadbound_battle", listOf(mapOf("profile" to "grunt", "amount" to "8")))
        replaceEventIf("champion_battle", listOf(mapOf("profile" to "ravager", "amount" to "6")))
        bundled.getConfigurationSection("events")?.getKeys(false)?.forEach { key ->
            if (config.contains("events.$key", true) && !config.contains("events.$key.difficulty", true)) {
                bundled.getString("events.$key.difficulty")?.let { config.set("events.$key.difficulty", it); added += "events.$key.difficulty" }
            }
        }
        listOf("dreadbound_battle" to (6 to 7), "champion_battle" to (4 to 3), "cosmic_wraith_battle" to (2 to 3),
            "reaper_battle" to (2 to 3), "frost_battle" to (2 to 3), "storm_battle" to (2 to 3), "venom_battle" to (2 to 3),
        ).forEach { (key, change) ->
            val path = "event-schedule.events.$key"
            if (config.contains(path, true) && config.getInt(path) == change.first) {
                config.set(path, change.second); added += "$path ${change.first} -> ${change.second}"
            }
        }
    }

    /** Version 8: softer Reaper and Frost Jarl effects, only where the abilities are still at the old values. */
    private fun softenAbilities(added: MutableList<String>) {
        SOFTENED_ABILITIES.groupBy { it[0] }.forEach { (mob, changes) ->
            val path = "mobs.$mob.boss.abilities"
            val abilities = config.getMapList(path).map { LinkedHashMap(it.mapKeys { (key, _) -> key.toString() }) }
            if (abilities.isEmpty()) return@forEach
            var changed = false
            abilities.forEach { ability ->
                val change = changes.firstOrNull { (_, type, effect, oldLevel, oldDuration) ->
                    ability["type"]?.toString() == type && ability["effect"]?.toString() == effect &&
                        (ability["level"]?.toString() ?: "1") == oldLevel && ability["duration"]?.toString()?.toDoubleOrNull() == oldDuration.toDouble()
                } ?: return@forEach
                ability["level"] = change[5].toInt()
                ability["duration"] = change[6].toInt()
                changed = true
                added += "mobs.$mob ${change[2]} softened"
            }
            if (changed) config.set(path, abilities)
        }
    }

    private fun copySection(from: ConfigurationSection, to: ConfigurationSection) = ContentFolder.copySection(from, to)


    private fun saveConfigFile() = config.save(dataFolder.toPath().resolve("config.yml").toFile())

    /** Warnings from the last [loadSettings] (things left out because they name a mob or event that doesn't exist). */
    @Volatile private var loadWarnings: List<String> = emptyList()

    /**
     * Reads config.yml and the content folders. A setting or event that names a mob or event that doesn't exist is
     * left out with a warning ([MissingContent]); anything else wrong fails the load. [withoutContent]: skip mobs/ and
     * events/ entirely (start-up fallback when they can't be read, so NPCs, dialogs and traders still work).
     */
    private fun loadSettings(withoutContent: Boolean = false): Settings {
        val warnings = mutableListOf<String>()
        val warn: (String) -> Unit = { warnings += it; logger.warning(it) }
        val maxMobs = config.getInt("max-mobs-per-wave", 100)
        require(maxMobs in 1..500) { "max-mobs-per-wave must be between 1 and 500" }
        val spawnDistance = config.getDouble("spawn-menu.distance", 3.0)
        require(spawnDistance in 1.0..16.0) { "spawn-menu.distance must be between 1 and 16" }

        // An empty mobs/ folder is fine: a server can run with no FemMobs mobs at all.
        val loadedProfiles = if (withoutContent) emptyMap() else mobFolder.load().values.associate { entry ->
            entry.id to runCatching { loadMobProfile(entry.id, entry.section) }
                .getOrElse { throw IllegalArgumentException("mobs/${entry.file}: ${it.message}", it) }
        }
        // A boss that summons a mob that isn't in mobs/ loses just that ability.
        val profiles = loadedProfiles.mapValues { (_, profile) ->
            val boss = profile.boss ?: return@mapValues profile
            val kept = boss.abilities.filter { ability ->
                val missing = ability.summonMobs.filter { it !in loadedProfiles }
                missing.forEach { warn("mobs.${profile.key}.boss: ${ability.label} summons '$it', which isn't in mobs/; that ability is left out") }
                missing.isEmpty()
            }
            if (kept.size == boss.abilities.size) profile
            else profile.copy(boss = BossSpec(boss.healthBarColor, boss.healthBarRange, boss.deathMessage, boss.particle, boss.particleCount, kept, boss.waveGapTicks))
        }

        Texts.load(this)
        val chat = ChatMessages.load()
        val maxEventRadius = config.getInt("max-event-radius", 200)
        require(maxEventRadius in EventFeature.MIN_RADIUS..1000) { "max-event-radius must be between ${EventFeature.MIN_RADIUS} and 1000" }
        val events = LinkedHashMap<String, EventSpec>()
        if (!withoutContent) eventFolder.load().values.forEach { entry ->
            val warnHere: (String) -> Unit = { warn("events/${entry.file}: $it") }
            val event = try { loadEvent(entry.id, entry.section, profiles, maxMobs, chat.events, warnHere) } catch (e: MissingContent) {
                warn("events/${entry.file}: event '${entry.id}' is left out: ${e.message}"); null
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("events/${entry.file}: ${e.message}", e)
            }
            if (event != null) events[entry.id] = event
        }
        Tuning.load(config.getConfigurationSection("advanced"))
        val mainWorld = config.getString("main-world")?.trim().orEmpty()
        if (mainWorld.isNotEmpty() && Bukkit.getWorld(mainWorld) == null) warn("main-world: world '$mainWorld' isn't loaded (yet); the server's first world is used until it is")
        val defaultWorld = mainWorld.ifEmpty { Bukkit.getWorlds().firstOrNull()?.name ?: "world" }
        val schedule = loadSchedule(config.getConfigurationSection("event-schedule"), events, maxEventRadius, warn, defaultWorld)
        Msg.prefix = chat.prefix
        MobLooks.enabled = config.getBoolean("mob-looks.enabled", false)
        return Settings(profiles, maxMobs, spawnDistance, events, maxEventRadius, schedule, loadNoSpawnZones(config.getConfigurationSection("no-spawn-zones"), defaultWorld), config.getBoolean("boss-abilities-ignore-armor", true), loadScaling(config.getConfigurationSection("event-scaling")),
            loadBossLoot(config.getConfigurationSection("boss-loot")), loadFightReports(config.getConfigurationSection("fight-reports")), chat,
            loadStructureSettings(config.getConfigurationSection("structures"), profiles, warn), loadStackSettings(config.getConfigurationSection("mob-stacking")), mainWorld)
            .also { loadWarnings = warnings }
    }

    /** An event mob whose event no longer exists (server restart, plugin reload, crash). */
    private fun isOrphan(entity: Entity): Boolean =
        entity.scoreboardTags.any { it.startsWith(RUN_TAG_PREFIX) } && !events.ownsEntity(entity)

    @EventHandler
    fun onDeath(event: EntityDeathEvent) {
        profileOf(event.entity)?.xp?.let { event.droppedExp = it }
        // A stack loses one mob; the rest of it takes its place before anything else counts the death.
        structures.onDeath(event.entity, stacker.onDeath(event.entity))
        instances.onDeath(event.entity, event.entity.killer)
        bodies.onMobDeath(event.entity)
        events.onDeath(event.entity, event.entity.killer)
        bosses.onDeath(event.entity, event.entity.killer)
        bosses.releaseGlow(event.entity)
    }

    /**
     * Before other plugins roll their drops: marks the player who will get a boss's loot on the boss, so FemItems
     * gives first-kill drops (trophies) to that player rather than to whoever landed the last hit.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onDeathMarkWinner(event: EntityDeathEvent) {
        runCatching { loot.markWinner(event.entity) }
            .onFailure { logger.log(java.util.logging.Level.WARNING, "Boss loot winner failed for ${event.entity.name}", it) }
    }

    /**
     * Right after FemItems (LOWEST, 2.46.0+) rolled a boss's drops, and before enchants that pull drops into the
     * killer's inventory (FemEnchants Telekinesis) could hand them all to the last hit.
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onDeathBossLoot(event: EntityDeathEvent) {
        runCatching { loot.onDeathDrops(event, final = false) }
            .onFailure { logger.log(java.util.logging.Level.WARNING, "Boss loot failed for ${event.entity.name}", it) }
    }

    /** After every other plugin has added its drops: any boss loot added late, then event drop tracking. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDeathDrops(event: EntityDeathEvent) {
        val handled = runCatching { loot.onDeathDrops(event, final = true) }
            .onFailure { logger.log(java.util.logging.Level.WARNING, "Boss loot failed for ${event.entity.name}", it) }
            .getOrDefault(false)
        if (handled) return
        events.onDeathDrops(event)
    }

    /** The killing blow of any kind marks a boss's loot winner before its death event (see BossLootFeature.onLethal). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLethalDamage(event: EntityDamageEvent) {
        runCatching { loot.onLethal(event) }
    }

    /** No pillaring up or walling a boss in: no blocks or buckets near a living boss (boss-loot.no-building-radius). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBuildNearBoss(event: org.bukkit.event.block.BlockPlaceEvent) {
        if (buildBlocked(event.player, event.block.location)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketNearBoss(event: org.bukkit.event.player.PlayerBucketEmptyEvent) {
        if (buildBlocked(event.player, event.block.location)) event.isCancelled = true
    }

    private fun buildBlocked(player: Player, spot: org.bukkit.Location): Boolean {
        val radius = bossLoot.noBuildingRadius
        if (radius <= 0 || player.hasPermission("femmobs.admin") || !bosses.anyNear(spot, radius.toDouble())) return false
        if (chat.bossNoBuilding.isNotBlank()) player.sendActionBar(net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().deserialize(chat.bossNoBuilding))
        return true
    }

    @EventHandler(ignoreCancelled = true)
    fun onItemMerge(event: ItemMergeEvent) = events.onItemMerge(event)

    /**
     * Smite resistance: a melee hit with a Smite weapon on a mob with `smite-resistance` loses that share of
     * Smite's bonus (2.5 per level). The hit is scaled as a whole, so half-charged swings and crits stay fair.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onSmiteHit(event: EntityDamageByEntityEvent) {
        if (event.cause != EntityDamageEvent.DamageCause.ENTITY_ATTACK && event.cause != EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK) return
        val player = event.damager as? Player ?: return
        val resistance = profileOf(event.entity)?.smiteResistance?.takeIf { it > 0 } ?: return
        val level = player.inventory.itemInMainHand.getEnchantmentLevel(Enchantment.SMITE)
        if (level <= 0) return
        val bonus = 2.5 * level
        val full = (player.getAttribute(Attribute.ATTACK_DAMAGE)?.value ?: 1.0) + bonus
        event.damage = event.damage * (full - bonus * resistance) / full
    }

    /**
     * FemMobs mobs never hurt each other: an archer's stray arrow (or a boss's own summoned wisp) used to wear
     * down grunts and bosses, and once finished off the Frost Jarl.
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onFriendlyFire(event: EntityDamageByEntityEvent) {
        val attacker = (event.damager as? Projectile)?.shooter as? Entity ?: event.damager
        if (attacker === event.entity) return
        fun femMob(entity: Entity) = entity.scoreboardTags.any { it.startsWith(BossFeature.PROFILE_TAG_PREFIX) }
        if (femMob(attacker) && femMob(event.entity)) event.isCancelled = true
    }

    /**
     * FemMobs mobs only go after players (and `/femmobs simulate` knights): zombies no longer chase villagers,
     * and no mob turns on iron golems, animals or pets, even when one of those attacks it first.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onFemMobTarget(event: EntityTargetLivingEntityEvent) {
        val target = event.target ?: return
        if (target is Player || SimulationFeature.isDummy(target)) return
        if (event.entity.scoreboardTags.any { it.startsWith(BossFeature.PROFILE_TAG_PREFIX) }) event.isCancelled = true
    }

    /** ...and don't hurt anything else by accident either (stray arrows, sweeps, fireballs into a villager). */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onFemMobHitsBystander(event: EntityDamageByEntityEvent) {
        val victim = event.entity as? LivingEntity ?: return
        if (victim is Player || SimulationFeature.isDummy(victim)) return
        val attacker = (event.damager as? Projectile)?.shooter as? Entity ?: event.damager
        if (attacker.scoreboardTags.any { it.startsWith(BossFeature.PROFILE_TAG_PREFIX) }) event.isCancelled = true
    }

    /** Fight reports: every hit between players and event mobs, after every plugin had its say. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFightDamage(event: EntityDamageEvent) = fights.onDamage(event)

    @EventHandler(priority = EventPriority.MONITOR)
    fun onFightDeath(event: PlayerDeathEvent) = fights.onPlayerDeath(event.player)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFightConsume(event: PlayerItemConsumeEvent) = fights.onConsume(event.player, event.item)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFightPotion(event: ProjectileLaunchEvent) {
        if (event.entity is org.bukkit.entity.ThrownPotion) (event.entity.shooter as? Player)?.let(fights::onThrowPotion)
    }

    /** Event bosses scaled for more players take proportionally less damage. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEventBossHurt(event: EntityDamageEvent) = events.onBossHurt(event)

    /** Tracks who takes part in events (melee or projectiles). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDamage(event: EntityDamageByEntityEvent) {
        loot.onDamage(event)
        val player = event.damager as? Player ?: (event.damager as? Projectile)?.shooter as? Player ?: return
        events.onDamage(event.entity, player)
    }

    /** Despawns, void falls, /kill and other removals also count as the mob being gone; chunk unloads do not. */
    @EventHandler
    fun onRemove(event: EntityRemoveEvent) {
        structures.onGone(event.entity)
        if (event.cause == EntityRemoveEvent.Cause.UNLOAD) return
        events.onGone(event.entity)
        bosses.onGone(event.entity)
        bosses.releaseGlow(event.entity)
        loot.onGone(event.entity)
    }

    /** An event mob that converts (husk to zombie, zombie to drowned, ...) keeps counting for its event. */
    @EventHandler(ignoreCancelled = true)
    fun onTransform(event: EntityTransformEvent) = events.onTransform(event)

    @EventHandler
    fun onEntitiesLoad(event: EntitiesLoadEvent) {
        event.entities.forEach { entity ->
            if (isOrphan(entity) || (StructureFeature.TAG in entity.scoreboardTags && !structures.tracks(entity))) entity.scheduler.run(this, { entity.remove() }, null)
            // Bosses lose their behavior task when their chunk unloads; restore it when it loads again.
            else if (BodyFeature.BODY_TAG in entity.scoreboardTags) entity.scheduler.run(this, { if (!bodies.isBody(entity)) entity.remove() }, null)
            else if (entity is LivingEntity) profileOf(entity)?.takeIf { it.boss != null || it.glowColor != null || it.body != null || it.aura != null }?.let { profile ->
                entity.scheduler.run(this, {
                    if (profile.boss != null || profile.glowColor != null) bosses.attach(entity, profile)
                    bodies.attach(entity, profile)
                }, null)
            }
        }
    }

    /** Removes orphaned event mobs near every online player, each on the thread that owns that player. */
    private fun sweepOrphansNearPlayers(sender: CommandSender?) {
        val found = AtomicInteger(0)
        val players = Bukkit.getOnlinePlayers().toList()
        val remaining = AtomicInteger(players.size)
        if (players.isEmpty()) { sender?.let { tellText(it, "admin.cleanup.no-players") }; return }
        players.forEach { player ->
            val scheduled = player.scheduler.run(this, {
                try {
                    player.getNearbyEntities(SWEEP_RADIUS, SWEEP_RADIUS, SWEEP_RADIUS).filter(::isOrphan).forEach { entity ->
                        found.incrementAndGet()
                        entity.scheduler.run(this, { entity.remove() }, null)
                    }
                } catch (e: IllegalStateException) {
                    logger.fine("Skipped part of the cleanup sweep near ${player.name}: ${e.message}")
                }
                if (remaining.decrementAndGet() == 0 && sender != null) tellText(sender, "admin.cleanup.removed-near-players", "count" to found.get())
            }, { if (remaining.decrementAndGet() == 0 && sender != null) tellText(sender, "admin.cleanup.removed", "count" to found.get()) })
            if (scheduled == null && remaining.decrementAndGet() == 0 && sender != null) tellText(sender, "admin.cleanup.removed", "count" to found.get())
        }
    }

    // ---------------------------------------------------------------- free spawning

    internal fun spawnProfile(
        profile: MobProfile,
        location: Location,
        reason: org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason = org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM,
        extra: (LivingEntity) -> Unit = {},
    ): LivingEntity {
        @Suppress("UNCHECKED_CAST")
        val type = profile.entityType.entityClass as Class<LivingEntity>
        // randomizeData = false skips vanilla spawn randomization (random babies, chicken jockeys,
        // random armor and weapons), so the profile alone decides how the mob looks.
        val entity = location.world.spawn(location, type, reason, false) { entity ->
            profile.applyTo(entity, logger)
            entity.addScoreboardTag(BossFeature.PROFILE_TAG_PREFIX + profile.key)
            extra(entity)
        }
        bosses.attach(entity, profile)
        bodies.attach(entity, profile)
        return entity
    }

    /** Spawns a profile a few blocks in front of the player, facing them. Not tied to any event. */
    internal fun spawnInFront(player: Player, profile: MobProfile, amount: Int) {
        val count = amount.coerceAtMost(settings.maxMobs)
        spawnInFront(player, profile.name, count) { location ->
            spawnProfile(profile, location) { it.addScoreboardTag(FREE_SPAWN_TAG) }
        }
    }

    /**
     * Finds room a few blocks in front of the player and calls [spawn] [count] times on the region that
     * owns that spot. Each location faces the player. Errors are reported to the player and logged.
     */
    internal fun spawnInFront(player: Player, label: String, count: Int, spawn: (Location) -> Unit) {
        val distance = settings.spawnDistance
        player.scheduler.run(this, {
            val origin = player.location
            val forward = origin.direction.setY(0.0).let { if (it.lengthSquared() < 1.0E-6) Vector(0.0, 0.0, 1.0) else it.normalize() }
            val target = origin.clone().add(forward.multiply(distance))
            target.yaw = origin.yaw + 180f
            target.pitch = 0f
            Bukkit.getRegionScheduler().execute(this, target) {
                val spot = standingSpot(target)
                if (spot == null) { tellText(player, "admin.spawn.no-room", "mob" to label); return@execute }
                try {
                    repeat(count) { index -> spawn(if (index == 0) spot else scatter(spot) ?: spot) }
                    tellText(player, "admin.spawn.spawned", "count" to count, "mob" to label)
                } catch (error: Throwable) {
                    logger.log(Level.WARNING, "Failed to spawn '$label' for ${player.name}", error)
                    tellText(player, "admin.spawn.failed", "mob" to label, "error" to error)
                }
            }
        }, null)
    }

    /** The first spot at or up to two blocks above [target] with room for a two-block-tall mob. */
    private fun standingSpot(target: Location): Location? = (0..2).asSequence()
        .map { dy -> target.clone().add(0.0, dy.toDouble(), 0.0) }
        .firstOrNull { it.block.isPassable && it.clone().add(0.0, 1.0, 0.0).block.isPassable }

    private fun scatter(spot: Location): Location? {
        val random = ThreadLocalRandom.current()
        val candidate = spot.clone().add(random.nextDouble(-1.5, 1.5), 0.0, random.nextDouble(-1.5, 1.5))
        if (!Bukkit.isOwnedByCurrentRegion(candidate)) return null
        return candidate.takeIf { it.block.isPassable && it.clone().add(0.0, 1.0, 0.0).block.isPassable }
    }

    // ---------------------------------------------------------------- menus

    internal fun openMainMenu(player: Player) {
        if (Bedrock.isBedrock(player) && BedrockForms.usable()) {
            BedrockAdminForms.openMainMenu(this, player)
            return
        }
        openChestMainMenu(player)
    }

    internal fun openChestMainMenu(player: Player) {
        val menu = Menu(3, t("admin.menu.title"))
        val bossBattles = settings.events.values.count { it.difficulty == Difficulty.BOSS }
        menu.set(10, Menu.icon(Material.IRON_SWORD, t("admin.menu.events.name"), lore = listOf(
            Menu.field(t("admin.menu.events.configured"), t("admin.menu.events.configured-value", "count" to settings.events.size, "bosses" to bossBattles)),
            Menu.field(t("admin.menu.events.running"), "${events.running.size}"),
            Component.empty(),
            *Menu.lines("admin.menu.events.about").toTypedArray(),
            Component.empty(),
            Menu.hint(t("admin.menu.events.click")),
        ))) { p, _ -> openEventList(p, 0) }
        menu.set(12, Menu.icon(Material.SPAWNER, t("admin.menu.mobs.name"), lore = listOf(
            Menu.field(t("admin.menu.mobs.profiles"), t("admin.menu.mobs.profiles-value", "count" to settings.profiles.size,
                "bosses" to settings.profiles.values.count { it.boss?.abilities?.isNotEmpty() == true })),
            Component.empty(),
            *Menu.lines("admin.menu.mobs.about").toTypedArray(),
            Component.empty(),
            Menu.hint(t("admin.menu.mobs.click")),
        ))) { p, _ -> openMobMenu(p, 0) }
        menu.set(14, Menu.icon(Material.EMERALD, t("admin.menu.traders.name"), lore = listOf(
            Menu.field(t("admin.menu.traders.saved"), "${traders.count}"),
            Component.empty(),
            *Menu.lines("admin.menu.traders.about").toTypedArray(),
            Component.empty(),
            Menu.hint(t("admin.menu.traders.click")),
        ))) { p, _ -> openTraderMenu(p, 0) }
        menu.set(16, Menu.icon(Material.MOSSY_STONE_BRICKS, t("admin.menu.world.name"), lore = listOf(
            Menu.field(t("admin.menu.world.structures"), onOffText(settings.structures.enabled)),
            Menu.field(t("admin.menu.world.stacking"), onOffText(settings.stacking.enabled)),
            Component.empty(),
            *Menu.lines("admin.menu.world.about").toTypedArray(),
            Component.empty(),
            Menu.hint(t("admin.menu.world.click")),
        ))) { p, _ -> openWorldMenu(p) }
        menu.set(22, Menu.icon(Material.BOOK, t("admin.menu.info.name", "version" to pluginMeta.version), NamedTextColor.YELLOW, listOf(
            Menu.field(t("admin.menu.info.schedule"), if (settings.schedule.enabled) t("admin.menu.info.schedule-on", "minutes" to settings.schedule.everyMinutes) else onOffText(false)),
            Menu.field(t("admin.menu.info.commands"), "/femmobs help"),
        )))
        menu.open(player)
    }

    private fun eventLore(spec: EventSpec): MutableList<Component> {
        val lore = mutableListOf<Component>()
        lore += Menu.tag(t(if (spec.difficulty == Difficulty.BOSS) "admin.menu.event.boss-battle" else "admin.menu.event.invasion",
            "difficulty" to spec.difficulty.label), spec.difficulty.color)
        lore += Component.empty()
        spec.boss?.let { boss ->
            val health = boss.attributes.entries.firstOrNull { it.key == Attribute.MAX_HEALTH }?.value ?: boss.health
            lore += Menu.field(t(if (spec.difficulty == Difficulty.BOSS) "admin.menu.event.boss" else "admin.menu.event.led-by"),
                boss.name + (health?.let { t("admin.menu.event.health-suffix", "health" to it.roundToInt()) } ?: ""))
        }
        lore += Menu.field(t("admin.menu.event.mobs"), spec.rosterText())
        lore += Menu.field(t("admin.menu.event.lasts"), t(if (spec.mode == EventMode.FIXED) "admin.menu.event.lasts-fixed" else "admin.menu.event.lasts-timed",
            "time" to EventFeature.humanTime(spec.durationSeconds), "mobs" to spec.mobs))
        spec.rewards?.let { lore += Menu.field(t("admin.menu.event.rewards"), t("admin.menu.event.rewards-value", "players" to it.minPlayers)) }
        settings.schedule.weights[spec.key]?.let { weight ->
            lore += Menu.field(t("admin.menu.event.schedule-chance"), EventFeature.percent(weight, settings.schedule.weights.values.sum()))
        }
        lore += Component.empty()
        lore += events.statusOf(spec.key)?.let { Menu.line(t("admin.menu.event.running", "status" to it), NamedTextColor.RED) }
            ?: Menu.line(t("admin.menu.event.idle"), NamedTextColor.DARK_GRAY)
        return lore
    }

    private fun nameColor(spec: EventSpec) = if (spec.difficulty == Difficulty.BOSS) NamedTextColor.RED else NamedTextColor.LIGHT_PURPLE

    private fun openEventList(player: Player, page: Int) {
        // Easy to hard, then boss battles.
        val ordered = settings.events.values.sortedBy { it.difficulty.ordinal }
        pagedMenu(player, t("admin.menu.events.name"), ordered, page, ::openEventList, ::openMainMenu, t("admin.menu.back-to-menu")) { menu, slot, spec ->
            val lore = eventLore(spec)
            lore += Component.empty()
            lore += Menu.hint(t("admin.menu.event.click"))
            menu.set(slot, Menu.icon(spec.icon, spec.name, nameColor(spec), lore)) { p, _ -> openEventRadius(p, spec.key) }
        }
    }

    /** Pick a radius; the event starts centered on the player. */
    private fun openEventRadius(player: Player, eventKey: String) {
        val spec = settings.events[eventKey] ?: return openEventList(player, 0)
        val menu = Menu(3, t("admin.menu.sub-title", "title" to spec.name))
        menu.set(4, Menu.icon(spec.icon, spec.name, nameColor(spec), eventLore(spec)))
        val radii = listOf(10, 15, 25, 50, 75, 100, 150).filter { it <= settings.maxEventRadius }
        radii.forEachIndexed { index, radius ->
            menu.set(10 + index, Menu.icon(Material.LIME_DYE, t("admin.menu.radius.start", "radius" to radius), NamedTextColor.GREEN, listOf(
                *Menu.lines("admin.menu.radius.about", "radius" to radius, "across" to radius * 2).toTypedArray(),
                Component.empty(),
                Menu.hint(t("admin.menu.radius.click")),
            ))) { p, _ -> p.closeInventory(); events.start(p, spec.key, radius) }
        }
        menu.set(18, Menu.back(t("admin.menu.back-to-events"))) { p, _ -> openEventList(p, 0) }
        if (events.isRunning(spec.key)) {
            menu.set(22, Menu.icon(Material.BARRIER, t("admin.menu.radius.stop"), NamedTextColor.RED, listOf(
                *Menu.lines("admin.menu.radius.stop-about").toTypedArray(),
                Component.empty(),
                Menu.hint(t("admin.menu.radius.stop-click")),
            ))) { p, _ -> p.closeInventory(); events.stop(p, spec.key) }
        }
        menu.set(26, Menu.icon(Material.PAPER, t("admin.menu.radius.other"), NamedTextColor.YELLOW, listOf(
            Menu.line("/event start ${spec.key} <radius>"),
            *Menu.lines("admin.menu.radius.other-about", "max" to settings.maxEventRadius).toTypedArray(),
        )))
        menu.open(player)
    }

    private fun toggleIcon(on: Boolean) = if (on) Material.LIME_DYE else Material.GRAY_DYE

    /** Structure respawns (all, and per type) and mob stacking, each a click to turn on or off. */
    private fun openWorldMenu(player: Player) {
        val s = settings.structures
        val menu = Menu(6, t("admin.menu.sub-title", "title" to t("admin.menu.world.name")))
        menu.set(11, Menu.icon(if (s.enabled) Material.MOSSY_STONE_BRICKS else Material.CRACKED_STONE_BRICKS, t("admin.menu.world.structures-name", "state" to onOffText(s.enabled)),
            if (s.enabled) NamedTextColor.GREEN else NamedTextColor.GRAY, listOf(
            Menu.field(t("admin.menu.world.active"), t("admin.menu.world.active-value", "structures" to structures.activeCount, "alive" to structures.aliveTotal, "max" to s.maxMobsTotal)),
            Menu.field(t("admin.menu.world.resting"), "${structures.restingCount}"),
            Component.empty(),
            *Menu.lines("admin.menu.world.structures-about").toTypedArray(),
            Component.empty(),
            Menu.hint(t("admin.menu.world.click-turn", "state" to onOffText(!s.enabled))),
        ))) { p, _ -> structures.toggle(p, null); reopenWorldMenu(p) }
        // Structure types fill rows 3 to 5 (up to 27 of them).
        s.types.values.take(27).forEachIndexed { index, type ->
            menu.set(18 + index, Menu.icon(toggleIcon(type.enabled), t("admin.menu.world.type-name", "type" to type.name, "state" to onOffText(type.enabled)),
                if (type.enabled) NamedTextColor.GREEN else NamedTextColor.GRAY, listOf(
                Menu.field(t("admin.menu.world.type-mobs"), t("admin.menu.world.type-mobs-value", "per-clear" to type.mobsPerClear, "at-once" to type.maxAlive, "per-player" to type.extraPerPlayer)),
                Menu.field(t("admin.menu.world.type-rests"), t("admin.menu.world.type-rests-value", "minutes" to type.cooldownMinutes)),
                Menu.field(t("admin.menu.world.type-spawns"), type.mobs.joinToString(", ") { it.profile?.name ?: it.key }),
                Component.empty(),
                Menu.line(t("admin.menu.world.type-more", "path" to "structures.types.${type.key}"), NamedTextColor.DARK_GRAY),
                Menu.hint(t("admin.menu.world.click-turn", "state" to onOffText(!type.enabled))),
            ))) { p, _ -> structures.toggle(p, type.key); reopenWorldMenu(p) }
        }
        val st = settings.stacking
        menu.set(15, Menu.icon(if (st.enabled) Material.SLIME_BALL else Material.GRAY_DYE, t("admin.menu.world.stacking-name", "state" to onOffText(st.enabled)),
            if (st.enabled) NamedTextColor.GREEN else NamedTextColor.GRAY, listOf(
            Menu.field(t("admin.menu.world.biggest"), t("admin.menu.world.biggest-value", "natural" to st.max(StackSource.NATURAL), "spawners" to st.max(StackSource.SPAWNER), "structures" to st.max(StackSource.STRUCTURE))),
            Menu.field(t("admin.menu.world.merge"), t("admin.menu.world.merge-value", "radius" to st.mergeRadius)),
            Component.empty(),
            *Menu.lines("admin.menu.world.stacking-about").toTypedArray(),
            Component.empty(),
            Menu.hint(t("admin.menu.world.click-turn", "state" to onOffText(!st.enabled))),
        ))) { p, _ -> stacker.toggle(p); reopenWorldMenu(p) }
        menu.set(Menu.BACK_SLOT, Menu.back(t("admin.menu.back-to-menu"))) { p, _ -> openMainMenu(p) }
        menu.set(49, Menu.icon(Material.PAPER, t("admin.menu.world.fine-tuning"), NamedTextColor.YELLOW,
            Menu.lines("admin.menu.world.fine-tuning-about")))
        menu.open(player)
    }

    /** Toggles save on the global thread; show the new state once that has run. */
    private fun reopenWorldMenu(player: Player) {
        player.scheduler.runDelayed(this, { if (player.openInventory.topInventory.holder is Menu) openWorldMenu(player) }, null, 5L)
    }

    /** Fills a 6-row menu with one page of [items] and adds back/previous/next on the bottom row, like FemItems. */
    private fun <T> pagedMenu(
        player: Player, title: String, items: List<T>, page: Int,
        reopen: (Player, Int) -> Unit, back: ((Player) -> Unit)?, backLabel: String,
        render: (Menu, Int, T) -> Unit,
    ): Menu {
        val pages = ((items.size + Menu.PAGE_SIZE - 1) / Menu.PAGE_SIZE).coerceAtLeast(1)
        val safePage = page.coerceIn(0, pages - 1)
        val menu = Menu(6, t("admin.menu.sub-title", "title" to title) + if (pages > 1) t("admin.menu.page", "page" to safePage + 1, "pages" to pages) else "")
        val first = safePage * Menu.PAGE_SIZE
        items.subList(first, minOf(first + Menu.PAGE_SIZE, items.size)).forEachIndexed { slot, item -> render(menu, slot, item) }
        if (back != null) menu.set(Menu.BACK_SLOT, Menu.back(backLabel)) { p, _ -> back(p) }
        if (safePage > 0) menu.set(Menu.PREVIOUS_SLOT, Menu.previous()) { p, _ -> reopen(p, safePage - 1) }
        if (safePage < pages - 1) menu.set(Menu.NEXT_SLOT, Menu.next()) { p, _ -> reopen(p, safePage + 1) }
        return menu.also { it.open(player) }
    }

    private fun openMobMenu(player: Player, page: Int) {
        val summoners = settings.profiles.values.flatMap { boss -> boss.boss?.abilities.orEmpty().flatMap { it.summonMobs }.map { it to boss } }
            .groupBy({ it.first }, { it.second.name })
        pagedMenu(player, t("admin.menu.mobs.name"), settings.profiles.values.toList(), page, ::openMobMenu, ::openMainMenu, t("admin.menu.back-to-menu")) { menu, slot, profile ->
            val lore = mutableListOf<Component>()
            val abilities = profile.boss?.abilities.orEmpty()
            when {
                abilities.isNotEmpty() -> lore += Menu.tag(t("admin.menu.mob.boss"), NamedTextColor.GOLD)
                profile.boss != null -> lore += Menu.tag(t("admin.menu.mob.mini-boss"), NamedTextColor.GOLD)
                profile.key in summoners -> lore += Menu.tag(t("admin.menu.mob.minion"), NamedTextColor.DARK_PURPLE)
            }
            if (lore.isNotEmpty()) lore += Component.empty()
            val maxHealth = profile.attributes.entries.firstOrNull { it.key == Attribute.MAX_HEALTH }?.value ?: profile.health
            maxHealth?.let { lore += Menu.field(t("admin.menu.mob.health"), t("admin.menu.mob.health-value", "health" to it.roundToInt())) }
            profile.attributes.entries.firstOrNull { it.key == Attribute.ATTACK_DAMAGE }?.value?.let { lore += Menu.field(t("admin.menu.mob.damage"), t("admin.menu.mob.damage-value", "damage" to it)) }
            profile.xp?.let { lore += Menu.field(t("admin.menu.mob.xp"), "$it") }
            if (abilities.isNotEmpty()) lore += Menu.field(t("admin.menu.mob.abilities"), abilities.joinToString(", ") { ability ->
                ability.label + (ability.effect?.let { " (${it.key.key.replace('_', ' ')})" } ?: "")
            })
            summoners[profile.key]?.let { lore += Menu.field(t("admin.menu.mob.summoned-by"), it.distinct().joinToString(", ")) }
            lore += Component.empty()
            lore += Menu.line(profile.key + (profile.tags.firstOrNull()?.let { " · $it" } ?: ""), NamedTextColor.DARK_GRAY)
            lore += Menu.hint(t("admin.menu.mob.click"))
            menu.set(slot, Menu.icon(profile.icon, profile.name, profile.nameColor, lore)) { p, click -> spawnInFront(p, profile, if (click.isShiftClick) 5 else 1) }
        }
    }

    private fun openTraderMenu(player: Player, page: Int) {
        val menu = pagedMenu(player, t("admin.menu.traders.name"), traders.saved.toList(), page, ::openTraderMenu, ::openMainMenu, t("admin.menu.back-to-menu")) { menu, slot, trader ->
            val lore = mutableListOf(
                Menu.field(t("admin.menu.trader.type"), traders.describeKind(trader)),
                Menu.field(t("admin.menu.trader.trades"), "${trader.trades.size}"),
            )
            trader.trades.take(6).forEach { trade -> lore += Menu.line("  • ${traders.tradeText(trade)}") }
            if (trader.trades.size > 6) lore += Menu.line(t("admin.menu.trader.more-trades", "count" to trader.trades.size - 6))
            lore += Component.empty()
            lore += Menu.line(trader.key, NamedTextColor.DARK_GRAY)
            lore += Menu.hint(t("admin.menu.trader.click"))
            val egg = if (trader.kind == TraderKind.VILLAGER) Material.VILLAGER_SPAWN_EGG else Material.WANDERING_TRADER_SPAWN_EGG
            menu.set(slot, Menu.icon(egg, traders.displayName(trader), lore = lore)) { p, click ->
                if (click.isShiftClick) { p.closeInventory(); traders.edit(p, trader.key) } else traders.spawnSaved(p, trader.key)
            }
        }
        menu.set(49, Menu.icon(Material.WRITABLE_BOOK, t("admin.menu.new-trader.name"), NamedTextColor.GREEN, listOf(
            *Menu.lines("admin.menu.new-trader.about").toTypedArray(),
            Menu.line("/villager create <name>"),
            Component.empty(),
            Menu.hint(t("admin.menu.new-trader.click")),
        ))) { p, _ ->
            p.closeInventory()
            p.sendMessage(Msg.commandText("/villager create <name>", "admin.menu.new-trader.command", fill = "/villager create"))
        }
    }

    @EventHandler
    fun onMenuClick(event: InventoryClickEvent) {
        val menu = event.view.topInventory.holder as? Menu ?: return
        event.isCancelled = true
        if (event.clickedInventory != event.view.topInventory || event.rawSlot !in 0 until menu.size) return
        val player = event.whoClicked as? Player ?: return
        val slot = event.rawSlot
        val click = event.click
        // Opening another inventory inside a click event is unreliable; act on the next tick.
        player.scheduler.run(this, { menu.click(player, slot, click) }, null)
    }

    /** Fireballs and skulls from boss ability steps never break blocks. */
    @EventHandler(ignoreCancelled = true)
    fun onStepShotExplode(event: org.bukkit.event.entity.EntityExplodeEvent) {
        if (BossFeature.STEP_SHOT_TAG in event.entity.scoreboardTags) event.blockList().clear()
    }

    @EventHandler
    fun onMenuDrag(event: InventoryDragEvent) {
        if (event.view.topInventory.holder is Menu) event.isCancelled = true
    }

    // ---------------------------------------------------------------- FemQuests

    /**
     * Called by FemQuests (by reflection, so keep the name and signature): where the FemMobs NPC whose `quest`
     * is [questline] stands, for its "return to <npc>" messages. Null if no NPC hands it out.
     */
    fun femQuestsNpcLocation(questline: String): Location? =
        if (::npcs.isInitialized) npcs.questNpcLocation(questline) else null

    // ---------------------------------------------------------------- FemItems

    /**
     * Called by FemItems (by reflection, so keep the name and signature): every mob id with its entity type, for
     * `/femitems spawner`. Bosses are left out: they can't go in a spawner.
     */
    fun femItemsSpawnerMobs(): Map<String, org.bukkit.entity.EntityType> = settings.profiles.filterValues { it.boss == null }.mapValues { it.value.entityType }

    // ---------------------------------------------------------------- messaging

    /** Sends a styled `[FemMobs]` line on the player's own thread (or straight to the console). */
    internal fun tell(sender: CommandSender, message: String) {
        if (sender is Player) sender.scheduler.run(this, { sender.say(message) }, null)
        else sender.say(message)
    }

    /** Sends [line] on the player's own thread (or straight to the console). */
    internal fun tell(sender: CommandSender, line: Component) {
        if (sender is Player) sender.scheduler.run(this, { sender.sendMessage(line) }, null)
        else sender.sendMessage(line)
    }

    /** [tell] for a messages.yml text (see [Msg.text]). */
    internal fun tellText(sender: CommandSender, key: String, vararg placeholders: Pair<String, Any?>, tone: Msg.Tone? = null) {
        if (!Texts.isOff(key)) tell(sender, Msg.text(key, *placeholders, tone = tone))
    }

    private fun isFolia(): Boolean =
        runCatching { Class.forName("io.papermc.paper.threadedregions.RegionizedServer") }.isSuccess

    /** Sets one config value (a toggle), saves config.yml and applies it without stopping running events. */
    internal fun setConfigValue(sender: CommandSender, path: String, value: Any, done: Component) =
        setConfigValues(sender, mapOf(path to value), done)

    /** Sets multiple config values atomically on the global scheduler, saving and applying once. */
    internal fun setConfigValues(sender: CommandSender, updates: Map<String, Any>, done: Component) {
        if (updates.isEmpty()) return
        Bukkit.getGlobalRegionScheduler().execute(this) {
            val previous = updates.keys.associateWith { config.get(it) }
            try {
                updates.forEach { (path, value) -> config.set(path, value) }
                settings = loadSettings()
                saveConfigFile()
                structures.applySettings()
                stacker.applySettings()
                tell(sender, done)
            } catch (e: Exception) {
                previous.forEach { (path, old) -> config.set(path, old) }
                logger.warning("Couldn't update config (${updates.keys.joinToString(", ")}): ${e.message}")
                tellText(sender, "admin.config-save-failed", "error" to e.message)
            }
        }
    }

    internal companion object {
        const val PERMISSION = "femmobs.admin"
        const val CONFIG_VERSION = 42
        /** Version 41 moved `mobs:` and `events:` out of config.yml into the mobs/ and events/ folders. */
        const val FOLDERS_VERSION = 41
        val BUNDLED_MOB_FILES = listOf("forsaken.yml", "molten.yml", "cosmic.yml", "reaper.yml", "frost.yml", "storm.yml", "venom.yml")
        val BUNDLED_EVENT_FILES = listOf("invasions.yml", "battles.yml")

        /** Version 37 boss stats: old health, new health, old attack, new attack (max health caps at 1024). */
        val BOSS_STATS_V37 = mapOf(
            "frost_jarl" to listOf(720.0, 960.0, 12.5, 15.0),
            "molten_warden" to listOf(760.0, 1000.0, 12.0, 14.5),
            "dreadbound" to listOf(94.0, 150.0, 7.0, 9.0),
            "champion" to listOf(780.0, 920.0, 15.0, 16.5),
            "hollow_reaper" to listOf(860.0, 980.0, 18.0, 19.0),
            "cosmic_wraith" to listOf(940.0, 1000.0, 11.5, 12.5),
            "storm_ronin" to listOf(720.0, 800.0, 11.5, 12.0),
            "venom_stalker" to listOf(930.0, 930.0, 15.0, 16.0),
        )

        val BOSS_ABILITY_ARMOR_COMMENT = listOf(
            "true: boss ability damage (slams, auras, lightning) skips armor; Protection, Resistance and difficulty",
            "still reduce it. Armor shrinks small hits the most, so without this a 6-damage lightning strike does",
            "about a quarter heart to netherite. false: abilities hit like melee.",
        )

        /** Mobs left out of stacking from version 17 on: water mobs and bats. */
        val STACK_IGNORE_V17 = listOf("SQUID", "GLOW_SQUID", "BAT", "DOLPHIN", "AXOLOTL", "COD", "SALMON", "TROPICAL_FISH", "PUFFERFISH", "TADPOLE")

        /** Version 14 boss health: old default to new (about 40 s for a maxed netherite player with Sharpness V). */
        val BOSS_HEALTH_V14 = mapOf(
            "champion" to (215.0 to 550.0), "molten_warden" to (260.0 to 590.0), "cosmic_wraith" to (230.0 to 590.0),
            "hollow_reaper" to (240.0 to 550.0), "frost_jarl" to (270.0 to 490.0), "storm_ronin" to (220.0 to 520.0),
            "venom_stalker" to (210.0 to 620.0),
        )

        /** Each boss's single summon ability before version 31 (profile, below-health %); null = it had none. */
        val BOSS_SUMMON_V30: Map<String, Pair<String, Double>?> = mapOf(
            "champion" to ("forsaken_guard" to 60.0), "molten_warden" to ("molten_spawn" to 50.0),
            "cosmic_wraith" to ("cosmic_shade" to 30.0), "hollow_reaper" to ("lost_soul" to 70.0),
            "frost_jarl" to ("frost_wisp" to 50.0), "storm_ronin" to null, "venom_stalker" to ("venom_spider" to 40.0),
        )

        /** Scheduled event chances: old default to version 34 (bosses about 19% -> 32% of scheduled events). */
        val SCHEDULE_V34 = mapOf(
            "grunt_invasion" to (35 to 25), "archer_invasion" to (30 to 20), "invasion" to (10 to 12), "dreadbound_battle" to (7 to 8),
            "champion_battle" to (3 to 5), "molten_warden_battle" to (3 to 5), "cosmic_wraith_battle" to (3 to 5), "reaper_battle" to (3 to 5),
            "frost_battle" to (3 to 5), "storm_battle" to (3 to 5), "venom_battle" to (3 to 5),
        )

        /** Minion profiles added in version 31 (never released; replaced whole on a config at 31). */
        val MINIONS_V31 = listOf("cinder_thrall", "ember_blaze", "astral_archer", "restless_dead", "grave_archer", "frozen_thrall",
            "storm_disciple", "storm_breeze", "venom_bogged", "blighted_husk")

        /** Boss battle escorts before version 31 (generic grunts, archers and ravagers). */
        val BOSS_ESCORT_V30: Map<String, List<Pair<String?, Int?>>> = mapOf(
            "champion_battle" to listOf("ravager" to 2, "grunt" to 2, "archer" to 4),
            "molten_warden_battle" to listOf("grunt" to 9, "ravager" to 1),
            "cosmic_wraith_battle" to listOf("archer" to 6, "grunt" to 4),
            "reaper_battle" to listOf("grunt" to 8, "archer" to 3),
            "frost_battle" to listOf("archer" to 6, "grunt" to 4),
            "storm_battle" to listOf("ravager" to 2, "grunt" to 6),
            "venom_battle" to listOf("archer" to 6, "grunt" to 4),
        )

        /** Version 11 melee damage per boss: old default to new. */
        val BOSS_DAMAGE_V11 = mapOf(
            "champion" to (10.5 to 12.0), "molten_warden" to (9.0 to 10.5), "cosmic_wraith" to (8.0 to 9.0),
            "hollow_reaper" to (13.0 to 14.5), "frost_jarl" to (8.0 to 9.0), "storm_ronin" to (8.0 to 9.0),
            "venom_stalker" to (9.0 to 10.0),
        )

        private data class AbilityDamage(val first: String, val second: String, val third: Double, val fourth: Int)

        /** Version 11 ability damage: mob, ability type, old default, new. */
        private val BOSS_ABILITY_DAMAGE_V11 = listOf(
            AbilityDamage("champion", "slam", 5.0, 6), AbilityDamage("molten_warden", "slam", 7.0, 8),
            AbilityDamage("cosmic_wraith", "lightning", 5.0, 6), AbilityDamage("hollow_reaper", "slam", 6.0, 7),
            AbilityDamage("frost_jarl", "slam", 6.0, 7), AbilityDamage("storm_ronin", "slam", 5.0, 6),
            AbilityDamage("storm_ronin", "lightning", 5.0, 6),
        )
        /** Boss battle rosters from earlier versions; replaced on upgrade only if still unchanged. */
        val OLD_BOSS_ESCORTS = mapOf(
            "molten_warden_battle" to listOf(mapOf("profile" to "grunt", "amount" to "6")),
            "cosmic_wraith_battle" to listOf(mapOf("profile" to "archer", "amount" to "6")),
            "reaper_battle" to listOf(mapOf("profile" to "grunt", "amount" to "6")),
            "frost_battle" to listOf(mapOf("profile" to "archer", "amount" to "6")),
            "storm_battle" to listOf(mapOf("profile" to "ravager", "amount" to "4")),
        )
        /** Events whose schedule chances are added to existing configs on upgrade. */
        val NEW_SCHEDULED_EVENTS = setOf("molten_warden_battle", "cosmic_wraith_battle", "reaper_battle", "frost_battle", "storm_battle", "venom_battle")
        /** Open-world boss battles; config version 39 moves their schedule chance to boss-arenas. */
        /** Structure rosters before version 40 (vanilla only), replaced only while still exactly these. */
        val STRUCTURE_MOBS_V39 = mapOf(
            "stronghold" to mapOf("silverfish" to 3, "zombie" to 2, "skeleton" to 2),
            "temple" to mapOf("husk" to 3, "skeleton" to 2),
            "ancient_city" to mapOf("skeleton" to 3, "stray" to 2),
            "igloo" to mapOf("stray" to 1),
            "mineshaft" to mapOf("zombie" to 3, "skeleton" to 2, "cave_spider" to 2),
            "trail_ruins" to mapOf("husk" to 3, "skeleton" to 2),
            "ruined_portal" to mapOf("zombified_piglin" to 2, "piglin" to 2),
        )
        val SCHEDULED_BOSS_BATTLES = listOf("champion_battle", "molten_warden_battle", "cosmic_wraith_battle", "reaper_battle", "frost_battle", "storm_battle", "venom_battle")

        /**
         * Version 8 softened some boss abilities. Each entry: mob, ability type, effect, old level, old duration,
         * new level, new duration. Applied on upgrade only to abilities still at the old values.
         */
        val SOFTENED_ABILITIES = listOf(
            listOf("hollow_reaper", "aura", "wither", "2", "5", "1", "4"),
            listOf("hollow_reaper", "aura", "darkness", "1", "6", "1", "4"),
            listOf("frost_jarl", "aura", "slowness", "3", "3", "2", "3"),
            listOf("frost_jarl", "aura", "mining_fatigue", "2", "6", "1", "6"),
        )
        /** Prefix of the per-event scoreboard tag on event mobs (same as older versions, so old leftovers are found). */
        const val RUN_TAG_PREFIX = "femmobs_"
        /** Marks mobs spawned from the mob menu or /mob. They are not tracked or cleaned up. */
        const val FREE_SPAWN_TAG = "femmobs.spawned"
        val SWEEP_RADIUS: Double get() = Tuning.current.cleanupRange
    }
}
