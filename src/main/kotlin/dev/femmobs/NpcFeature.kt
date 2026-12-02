package dev.femmobs

import com.destroystokyo.paper.profile.ProfileProperty
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.datacomponent.item.ResolvableProfile
import io.papermc.paper.dialog.Dialog
import io.papermc.paper.entity.LookAnchor
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.body.DialogBody
import io.papermc.paper.registry.data.dialog.type.DialogType
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.key.Key
import net.kyori.adventure.sound.Sound
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickCallback
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.attribute.Attribute
import org.bukkit.command.CommandSender
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mannequin
import org.bukkit.entity.Mob
import org.bukkit.entity.Player
import org.bukkit.entity.Pose
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.PlayerInteractAtEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.EntitiesLoadEvent
import org.bukkit.inventory.EquipmentSlot
import java.io.File
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level

/**
 * NPCs. They are real, non-persistent entities (a player-shaped Mannequin by default) spawned from npcs.yml whenever
 * their chunk loads, so the file is always the truth and nothing is left behind in the world. Right-clicking one runs
 * its actions (or opens its dialog / FemQuests questline) through [DialogFeature].
 */
class NpcFeature(private val plugin: FemMobsPlugin, dataFolder: File, private val dialogs: DialogFeature) : Listener {
    private val npcFile = File(dataFolder, "npcs.yml")
    private val npcStore = NpcStore(npcFile, plugin.logger)
    private val saveLock = Any()

    @Volatile private var npcs: Map<String, NpcSpec> = emptyMap()

    /** NPC id → the entity currently standing in for it. */
    private val alive = ConcurrentHashMap<String, UUID>()
    private val lookTasks = ConcurrentHashMap<UUID, ScheduledTask>()
    private val lastClick = ConcurrentHashMap<String, Long>()
    private val quests get() = dialogs.quests
    /** Image skins (`miner.png`, URLs) → MineSkin textures; NPCs wearing one respawn once it's ready. */
    private val skins = SkinService(plugin, dataFolder) { skin, slim ->
        Bukkit.getGlobalRegionScheduler().execute(plugin) {
            npcs.values.filter { it.skin == skin && it.slim == slim }.forEach(::respawn)
        }
    }

    val count get() = npcs.size

    // ---------------------------------------------------------------- loading

    fun load() {
        // First start: the server's quest givers (names, skins, items), not placed yet.
        if (!npcFile.exists()) plugin.saveResource("npcs.yml", false)
        val loaded = npcStore.load()
        skins.folder.mkdirs()
        SkinService.BUNDLED.filter { !File(skins.folder, it).exists() }.forEach { plugin.saveResource("skins/$it", false) }
        skins.load()
        skins.preload(loaded.values.mapNotNull { n -> n.skin?.let { it to n.slim } })
        val old = npcs
        npcs = loaded
        // Respawn what changed (or everything on the first load); remove NPCs that are gone.
        old.keys.filter { it !in loaded }.forEach(::despawn)
        loaded.values.filter { old[it.id] != it || alive[it.id] == null }.forEach(::respawn)
        loaded.values.forEach { npc ->
            npc.dialog?.takeIf { !dialogs.has(it) }?.let { plugin.logger.warning("NPC '${npc.id}' uses unknown dialog '$it'") }
        }
    }

    fun shutdown() {
        skins.shutdown()
        lookTasks.values.forEach { runCatching { it.cancel() } }
        lookTasks.clear()
        // Non-persistent, so a server stop drops them anyway; on Paper also remove them for a plugin reload.
        if (runCatching { Class.forName("io.papermc.paper.threadedregions.RegionizedServer") }.isFailure) {
            alive.values.forEach { id -> runCatching { Bukkit.getEntity(id)?.remove() } }
        }
        alive.clear()
    }

    private fun save() {
        val snapshot = npcs.values.toList()
        Bukkit.getAsyncScheduler().runNow(plugin) {
            synchronized(saveLock) {
                runCatching { npcStore.save(snapshot) }.onFailure { plugin.logger.log(Level.WARNING, "Could not save npcs.yml", it) }
            }
        }
    }

    private fun putAll(added: List<NpcSpec>) {
        npcs = LinkedHashMap(npcs).apply { added.forEach { put(it.id, it) } }
        save()
        added.forEach(::respawn)
    }

    private fun put(npc: NpcSpec) {
        npcs = LinkedHashMap(npcs).apply { put(npc.id, npc) }
        save()
        respawn(npc)
    }

    // ---------------------------------------------------------------- entities

    private fun entityOf(id: String): Entity? = alive[id]?.let { Bukkit.getEntity(it) }?.takeIf { it.isValid }

    private fun despawn(id: String) {
        val uuid = alive.remove(id) ?: return
        lookTasks.remove(uuid)?.let { runCatching { it.cancel() } }
        Bukkit.getEntity(uuid)?.let { e -> e.scheduler.run(plugin, { e.remove() }, null) }
    }

    /** Removes the NPC's entity (if any) and spawns it again from its current settings, if its chunk is loaded. */
    private fun respawn(npc: NpcSpec) {
        despawn(npc.id)
        val location = npc.location() ?: return
        Bukkit.getRegionScheduler().runDelayed(plugin, location, { spawnHere(npc.id) }, 2L)
    }

    /** Spawns [id] if its chunk is loaded and it isn't standing there already. Region thread. */
    private fun spawnHere(id: String) {
        val npc = npcs[id] ?: return
        val location = npc.location() ?: return
        if (!location.world.isChunkLoaded(npc.chunkX, npc.chunkZ)) return
        if (entityOf(id) != null) return
        val entity = runCatching {
            location.world.spawnEntity(location, npc.type, CreatureSpawnEvent.SpawnReason.CUSTOM) { configure(it, npc) }
        }.onFailure { plugin.logger.warning("Could not spawn NPC '$id' (${npc.type}): ${it.message}") }.getOrNull() ?: return
        if (!entity.isValid) { plugin.logger.warning("NPC '$id' was blocked from spawning (by another plugin or the world)."); return }
        alive[id] = entity.uniqueId
        if (npc.lookAtPlayers) startLooking(entity, npc)
    }

    private fun configure(entity: Entity, npc: NpcSpec) {
        entity.addScoreboardTag(TAG)
        entity.addScoreboardTag(TAG_PREFIX + npc.id)
        entity.isPersistent = false
        entity.isSilent = true
        entity.isInvulnerable = true
        val name = parse(npc.name)
        entity.customName(name)
        entity.isCustomNameVisible = npc.showName && PlainTextComponentSerializer.plainText().serialize(name).isNotBlank()
        entity.setGravity(npc.type != EntityType.MANNEQUIN || npc.pose == null)
        if (entity is Mob) entity.setAI(false)
        if (entity is LivingEntity) {
            entity.removeWhenFarAway = false
            entity.isCollidable = npc.collidable
            entity.getAttribute(Attribute.SCALE)?.baseValue = npc.scale.coerceIn(0.0625, 16.0)
            entity.equipment?.let { eq ->
                npc.equipment.forEach { (slot, item) ->
                    eq.setItem(slot, item.clone())
                    if (entity is Mob) runCatching { eq.setDropChance(slot, 0f) }
                }
            }
        }
        if (npc.glowing) {
            entity.isGlowing = true
            npc.glowColor?.let { glowTeam(entity, it) }
        }
        npc.pose?.let { pose -> runCatching { entity.setPose(pose, true) } }
        if (entity is Mannequin) {
            runCatching { entity.profile = profile(npc) }.onFailure { plugin.logger.warning("NPC '${npc.id}': bad skin '${npc.skin}': ${it.message}") }
            entity.isImmovable = true
            runCatching { entity.description = npc.description?.let(::parse) }
        }
    }

    private fun profile(npc: NpcSpec): ResolvableProfile {
        val skin = npc.skin ?: return Mannequin.defaultProfile()
        val builder = ResolvableProfile.resolvableProfile()
        when {
            skin.startsWith("texture:") -> {
                val parts = skin.removePrefix("texture:").split(':')
                builder.addProperty(ProfileProperty("textures", parts[0], parts.getOrNull(1)?.takeIf { it.isNotBlank() }))
            }
            // An image: the default look until MineSkin's texture is ready, then the NPC respawns with it.
            skins.isImage(skin) -> {
                val texture = skins.texture(skin, npc.slim) ?: return Mannequin.defaultProfile()
                builder.addProperty(ProfileProperty("textures", texture.value, texture.signature))
            }
            else -> builder.name(skin)
        }
        if (npc.slim) builder.skinPatch { it.model(org.bukkit.profile.PlayerTextures.SkinModel.SLIM) }
        return builder.build()
    }

    private fun glowTeam(entity: Entity, color: NamedTextColor) {
        runCatching {
            val board = Bukkit.getScoreboardManager().mainScoreboard
            val name = "femmobs_glow_$color".take(64)
            val team = board.getTeam(name) ?: board.registerNewTeam(name).also { it.color(color) }
            team.addEntity(entity)
        }
    }

    /** Turns the NPC's head to the nearest player in range, and back to its own facing when nobody is near. */
    private fun startLooking(entity: Entity, npc: NpcSpec) {
        var watching = false
        val task = entity.scheduler.runAtFixedRate(plugin, { _ ->
            val target = entity.location.getNearbyPlayers(npc.lookDistance)
                .filter { it.gameMode != org.bukkit.GameMode.SPECTATOR }
                .minByOrNull { it.location.distanceSquared(entity.location) }
            if (target != null) {
                entity.lookAt(target.eyeLocation, LookAnchor.EYES)
                if (entity is LivingEntity) entity.bodyYaw = entity.location.yaw
                watching = true
            } else if (watching) {
                entity.setRotation(npc.yaw, npc.pitch)
                if (entity is LivingEntity) entity.bodyYaw = npc.yaw
                watching = false
            }
        }, { lookTasks.remove(entity.uniqueId) }, 1L, 4L)
        if (task != null) lookTasks[entity.uniqueId] = task
    }

    @EventHandler
    fun onChunkLoad(event: ChunkLoadEvent) {
        val world = event.world.name
        val c = event.chunk
        npcs.values.filter { it.world == world && it.chunkX == c.x && it.chunkZ == c.z }.forEach { npc ->
            npc.location()?.let { loc -> Bukkit.getRegionScheduler().runDelayed(plugin, loc, { spawnHere(npc.id) }, 1L) }
        }
    }

    /** Never expected (NPCs aren't saved), but an NPC entity that isn't the current one is removed. */
    @EventHandler
    fun onEntitiesLoad(event: EntitiesLoadEvent) {
        event.entities.filter { TAG in it.scoreboardTags && it.uniqueId !in alive.values }
            .forEach { e -> e.scheduler.run(plugin, { e.remove() }, null) }
    }

    /**
     * NPCs are not mobs: protection plugins (Lands, WorldGuard, spawn plugins) that turn off mob spawning in an
     * area would otherwise block them, e.g. a bus driver at spawn. The tags are set before the spawn event fires,
     * so only FemMobs' own NPC spawns are let through.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onNpcSpawn(event: CreatureSpawnEvent) {
        if (event.isCancelled && event.spawnReason == CreatureSpawnEvent.SpawnReason.CUSTOM && TAG in event.entity.scoreboardTags) {
            event.isCancelled = false
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDamage(event: EntityDamageEvent) {
        if (TAG in event.entity.scoreboardTags) event.isCancelled = true
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        lastClick.keys.removeIf { it.startsWith(event.player.uniqueId.toString()) }
    }

    // ---------------------------------------------------------------- clicking

    @EventHandler(priority = EventPriority.LOW)
    fun onInteractEntity(event: PlayerInteractEntityEvent) = handleClick(event)

    @EventHandler(priority = EventPriority.LOW)
    fun onInteractAtEntity(event: PlayerInteractAtEntityEvent) = handleClick(event)

    private fun handleClick(event: PlayerInteractEntityEvent) {
        val tags = event.rightClicked.scoreboardTags
        if (TAG !in tags) return
        // No trading, no name tags, no armor swapping.
        event.isCancelled = true
        if (event.hand != EquipmentSlot.HAND) return
        val id = tags.firstOrNull { it.startsWith(TAG_PREFIX) }?.removePrefix(TAG_PREFIX) ?: return
        val npc = npcs[id] ?: return
        val player = event.player
        val now = System.currentTimeMillis()
        val key = "${player.uniqueId}:$id"
        val last = lastClick[key] ?: 0
        if (now - last < npc.cooldownMs.coerceAtLeast(250)) return
        lastClick[key] = now
        if (npc.permission != null && !player.hasPermission(npc.permission)) return
        player.scheduler.run(plugin, { click(player, npc) }, null)
    }

    /** What a right-click does. Player thread. */
    private fun click(player: Player, npc: NpcSpec) {
        quests.talk(player, setOfNotNull(npc.id, plain(npc.name), npc.quest))
        val actions = npc.actions.ifEmpty {
            when {
                npc.dialog != null -> listOf("dialog ${npc.dialog}")
                npc.quest != null -> listOf("quest")
                else -> emptyList()
            }
        }
        dialogs.run(player, DialogFeature.Context(npc), actions)
    }

    private fun parse(text: String): Component = MiniText.parse(text)
    private fun plain(text: String): String = MiniText.plain(text)

    // ---------------------------------------------------------------- FemQuests

    /** Where the NPC handing out [questline] stands (for FemQuests' "return to" messages), if one exists. */
    fun questNpcLocation(questline: String): Location? =
        npcs.values.firstOrNull { it.quest.equals(questline, ignoreCase = true) }?.location()

    // ---------------------------------------------------------------- commands

    private val npcSuggestions = SuggestionProvider<CommandSourceStack> { _, b ->
        npcs.keys.filter { it.startsWith(b.remainingLowerCase) }.forEach(b::suggest); b.buildFuture()
    }
    private val optionSuggestions = SuggestionProvider<CommandSourceStack> { _, b ->
        OPTIONS.keys.filter { it.startsWith(b.remainingLowerCase) }.forEach(b::suggest); b.buildFuture()
    }
    private val valueSuggestions = SuggestionProvider<CommandSourceStack> { ctx, b ->
        val option = runCatching { StringArgumentType.getString(ctx, "option") }.getOrNull()?.lowercase()
        val values: List<String> = when (option) {
            "type" -> EntityType.entries.filter { it.isSpawnable && it.isAlive }.map { it.name.lowercase() }
            "pose" -> Mannequin.validPoses().map { it.name.lowercase() } + "none"
            "glow-color" -> NamedTextColor.NAMES.keys().toList()
            "dialog" -> dialogs.ids().toList() + "none"
            "quest" -> quests.questlines() + "none"
            "show-name", "look-at-players", "glowing", "collidable", "slim" -> listOf("true", "false")
            "skin" -> skins.files() + Bukkit.getOnlinePlayers().map { it.name } + "none"
            "permission", "description" -> listOf("none")
            else -> emptyList()
        }
        values.filter { it.lowercase().startsWith(b.remainingLowerCase) }.forEach(b::suggest)
        b.buildFuture()
    }
    private val slotSuggestions = SuggestionProvider<CommandSourceStack> { _, b ->
        listOf("hand", "off_hand", "head", "chest", "legs", "feet").filter { it.startsWith(b.remainingLowerCase) }.forEach(b::suggest); b.buildFuture()
    }

    private fun CommandContext<CommandSourceStack>.str(name: String) = StringArgumentType.getString(this, name)
    private val CommandContext<CommandSourceStack>.sender: CommandSender get() = source.sender

    fun command(): LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("npc")
        .executes { ctx -> help(ctx.sender); 1 }
        .then(Commands.literal("create").then(Commands.argument("id", StringArgumentType.word())
            .executes { ctx -> create(ctx.sender, ctx.str("id"), null) }
            .then(Commands.argument("name", StringArgumentType.greedyString())
                .executes { ctx -> create(ctx.sender, ctx.str("id"), ctx.str("name")) })))
        .then(Commands.literal("remove").then(Commands.argument("id", StringArgumentType.word()).suggests(npcSuggestions)
            .executes { ctx -> remove(ctx.sender, ctx.str("id")) }))
        .then(Commands.literal("list").executes { ctx -> list(ctx.sender) })
        .then(Commands.literal("info").then(Commands.argument("id", StringArgumentType.word()).suggests(npcSuggestions)
            .executes { ctx -> info(ctx.sender, ctx.str("id")) }))
        .then(Commands.literal("movehere").then(Commands.argument("id", StringArgumentType.word()).suggests(npcSuggestions)
            .executes { ctx -> moveHere(ctx.sender, ctx.str("id")) }))
        .then(Commands.literal("tp").then(Commands.argument("id", StringArgumentType.word()).suggests(npcSuggestions)
            .executes { ctx -> teleport(ctx.sender, ctx.str("id")) }))
        .then(Commands.literal("copy").then(Commands.argument("id", StringArgumentType.word()).suggests(npcSuggestions)
            .then(Commands.argument("new", StringArgumentType.word()).executes { ctx -> copy(ctx.sender, ctx.str("id"), ctx.str("new")) })))
        .then(Commands.literal("set").then(Commands.argument("id", StringArgumentType.word()).suggests(npcSuggestions)
            .then(Commands.argument("option", StringArgumentType.word()).suggests(optionSuggestions)
                .then(Commands.argument("value", StringArgumentType.greedyString()).suggests(valueSuggestions)
                    .executes { ctx -> set(ctx.sender, ctx.str("id"), ctx.str("option"), ctx.str("value")) }))))
        .then(Commands.literal("equip").then(Commands.argument("id", StringArgumentType.word()).suggests(npcSuggestions)
            .then(Commands.argument("slot", StringArgumentType.word()).suggests(slotSuggestions)
                .executes { ctx -> equip(ctx.sender, ctx.str("id"), ctx.str("slot")) })))
        .then(Commands.literal("action").then(Commands.argument("id", StringArgumentType.word()).suggests(npcSuggestions)
            .executes { ctx -> listActions(ctx.sender, ctx.str("id")) }
            .then(Commands.literal("add").then(Commands.argument("action", StringArgumentType.greedyString())
                .executes { ctx -> editActions(ctx.sender, ctx.str("id")) { it + ctx.str("action") } }))
            .then(Commands.literal("remove").then(Commands.argument("number", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1))
                .executes { ctx ->
                    val n = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "number")
                    editActions(ctx.sender, ctx.str("id")) { list -> list.filterIndexed { i, _ -> i != n - 1 } }
                }))
            .then(Commands.literal("clear").executes { ctx -> editActions(ctx.sender, ctx.str("id")) { emptyList() } })))
        .then(Commands.literal("skins").executes { ctx -> listSkins(ctx.sender) })
        .then(Commands.literal("import").then(Commands.literal("quests")
            .executes { ctx -> importQuests(ctx.sender, false) }
            .then(Commands.literal("here").executes { ctx -> importQuests(ctx.sender, true) })))

    private fun help(sender: CommandSender) {
        sender.sendMessage(Msg.line("NPCs (${npcs.size})", Msg.Tone.INFO))
        listOf(
            "/femmobs npc create <id> [name]" to "an NPC where you stand, with your skin",
            "/femmobs npc set <id> <option> <value>" to "name, skin, type, dialog, quest, glowing, ...",
            "/femmobs npc equip <id> <slot>" to "give it the item in your hand (empty hand clears)",
            "/femmobs npc action <id> add <action>" to "message, command, console, sound, dialog, quest, set",
            "/femmobs npc movehere <id>" to "move it to where you stand",
            "/femmobs npc info <id>" to "all its settings",
            "/femmobs npc list" to "every NPC",
            "/femmobs npc copy <id> <new id>" to "duplicate an NPC where you stand",
            "/femmobs npc remove <id>" to "delete an NPC",
            "/femmobs npc import quests [here]" to "place every unplaced quest NPC at its known spot (or around you)",
            "/femmobs npc skins" to "skin images in plugins/FemMobs/skins and whether they're uploaded",
        ).forEach { (c, d) -> sender.sendMessage(Msg.command(c, d)) }
        if (!quests.available) sender.sendMessage(Msg.detail("FemQuests isn't running, so 'quest' does nothing yet."))
    }

    private fun find(sender: CommandSender, id: String): NpcSpec? =
        npcs[id] ?: npcs.values.firstOrNull { it.id.equals(id, true) } ?: run { sender.say("Unknown NPC '$id'."); null }

    private fun create(sender: CommandSender, id: String, name: String?): Int {
        if (sender !is Player) { sender.say("Only a player can create an NPC where they stand."); return 0 }
        if (!ID.matches(id)) { sender.say("NPC ids can only use a-z, 0-9, _ and -."); return 0 }
        if (npcs.keys.any { it.equals(id, true) }) { sender.say("An NPC called '$id' already exists."); return 0 }
        val npc = NpcSpec(id = id.lowercase(), name = name ?: id, skin = sender.name, world = "", x = 0.0, y = 0.0, z = 0.0, yaw = 0f, pitch = 0f)
            .at(sender.location)
        put(npc)
        sender.say("Spawned NPC '${npc.id}'. Change it with /femmobs npc set ${npc.id} <option> <value>.")
        return 1
    }

    private fun remove(sender: CommandSender, id: String): Int {
        val npc = find(sender, id) ?: return 0
        npcs = LinkedHashMap(npcs).apply { remove(npc.id) }
        despawn(npc.id)
        save()
        sender.say("Deleted NPC '${npc.id}'.")
        return 1
    }

    private fun list(sender: CommandSender): Int {
        if (npcs.isEmpty()) { sender.say("No NPCs yet. Make one with /femmobs npc create <id>."); return 1 }
        sender.sendMessage(Msg.line("NPCs (${npcs.size})", Msg.Tone.INFO))
        npcs.values.sortedBy { it.id }.forEach { n ->
            val does = listOfNotNull(n.dialog?.let { "dialog $it" }, n.quest?.let { "quest $it" },
                n.actions.size.takeIf { it > 0 }?.let { "$it action(s)" }).joinToString(", ").ifEmpty { "does nothing yet" }
            val where = if (n.placed) "${n.world} ${n.x.toInt()} ${n.y.toInt()} ${n.z.toInt()}" else "not placed"
            val (tag, color) = when {
                !n.placed -> "not placed" to Msg.ERROR_COLOR
                entityOf(n.id) != null -> "here" to Msg.SUCCESS_COLOR
                else -> "unloaded" to Msg.MUTED_COLOR
            }
            sender.sendMessage(Msg.entry(n.id, "${plain(n.name)} · $where · $does",
                if (n.placed) "/femmobs npc info ${n.id}" else "/femmobs npc movehere ${n.id}", run = true,
                hover = if (n.placed) "Click for details" else "Click to place it where you stand", tag = tag, tagColor = color))
        }
        return 1
    }

    private fun info(sender: CommandSender, id: String): Int {
        val n = find(sender, id) ?: return 0
        sender.sendMessage(Msg.line("NPC ${n.id}", Msg.Tone.INFO))
        listOf(
            "name" to n.name, "type" to n.type.name.lowercase(), "skin" to (n.skin ?: "default") + if (n.slim) " (slim)" else "",
            "location" to if (!n.placed) "not placed (/femmobs npc movehere ${n.id})"
                else "${n.world} ${"%.1f".format(n.x)} ${"%.1f".format(n.y)} ${"%.1f".format(n.z)}",
            "show-name" to "${n.showName}", "description" to (n.description ?: "none"),
            "look-at-players" to "${n.lookAtPlayers} (${n.lookDistance} blocks)",
            "glowing" to "${n.glowing}${n.glowColor?.let { " ($it)" } ?: ""}", "scale" to "${n.scale}",
            "pose" to (n.pose?.name?.lowercase() ?: "standing"), "collidable" to "${n.collidable}",
            "equipment" to n.equipment.entries.joinToString { (slot, item) -> "${NpcStore.slotName(slot)}: ${item.type.name.lowercase()}" }.ifEmpty { "none" },
            "dialog" to (n.dialog ?: "none"), "quest" to (n.quest ?: "none"),
            "actions" to if (n.actions.isEmpty()) "none (opens its dialog, else its quest)" else n.actions.joinToString(" | "),
            "cooldown" to "${n.cooldownMs / 1000.0}s", "permission" to (n.permission ?: "none"),
        ).forEach { (k, v) -> sender.sendMessage(Msg.detail("$k: $v")) }
        return 1
    }

    private fun moveHere(sender: CommandSender, id: String): Int {
        if (sender !is Player) { sender.say("Only a player can do that."); return 0 }
        val n = find(sender, id) ?: return 0
        put(n.at(sender.location))
        sender.say("Moved NPC '${n.id}' to you.")
        return 1
    }

    private fun teleport(sender: CommandSender, id: String): Int {
        if (sender !is Player) { sender.say("Only a player can do that."); return 0 }
        val n = find(sender, id) ?: return 0
        val loc = n.location() ?: run {
            sender.say(if (!n.placed) "NPC '${n.id}' isn't placed yet. Use /femmobs npc movehere ${n.id}." else "NPC '${n.id}' is in world '${n.world}', which isn't loaded.")
            return 0
        }
        sender.teleportAsync(loc)
        return 1
    }

    private fun copy(sender: CommandSender, id: String, newId: String): Int {
        if (sender !is Player) { sender.say("Only a player can do that."); return 0 }
        val n = find(sender, id) ?: return 0
        if (!ID.matches(newId) || npcs.keys.any { it.equals(newId, true) }) { sender.say("Can't use '$newId' as an id: taken or invalid."); return 0 }
        put(n.copy(id = newId.lowercase()).at(sender.location))
        sender.say("Spawned NPC '${newId.lowercase()}', a copy of '${n.id}'.")
        return 1
    }

    private fun set(sender: CommandSender, id: String, option: String, rawValue: String): Int {
        val n = find(sender, id) ?: return 0
        val value = rawValue.trim()
        val none = value.lowercase() in setOf("none", "off", "null", "-", "")
        fun bool() = when (value.lowercase()) { "true", "on", "yes" -> true; "false", "off", "no" -> false; else -> error("use true or false") }
        val updated = try {
            when (option.lowercase()) {
                "name" -> n.copy(name = value)
                "type" -> n.copy(type = EntityType.valueOf(value.uppercase()).also { require(it.isSpawnable && it.isAlive) { "not a living, spawnable type" } })
                "skin" -> n.copy(skin = if (none) null else value)
                "slim" -> n.copy(slim = bool())
                "show-name" -> n.copy(showName = bool())
                "description" -> n.copy(description = if (none) null else value)
                "look-at-players" -> n.copy(lookAtPlayers = bool())
                "look-distance" -> n.copy(lookDistance = value.toDouble().coerceIn(1.0, 32.0))
                "glowing" -> n.copy(glowing = bool())
                "glow-color" -> n.copy(glowColor = if (none) null else NamedTextColor.NAMES.value(value.lowercase()) ?: error("unknown color"), glowing = !none || n.glowing)
                "scale" -> n.copy(scale = value.toDouble().coerceIn(0.0625, 16.0))
                "pose" -> n.copy(pose = if (none) null else Pose.valueOf(value.uppercase()))
                "collidable" -> n.copy(collidable = bool())
                "dialog" -> n.copy(dialog = if (none) null else value).also { if (!none && !dialogs.has(value)) sender.say("Note: there's no dialog '$value' in plugins/FemMobs/dialogs/ yet.") }
                "quest" -> n.copy(quest = if (none) null else value).also {
                    if (!none && quests.available && quests.questlines().none { q -> q.equals(value, true) }) sender.say("Note: FemQuests has no questline '$value'.")
                }
                "cooldown" -> n.copy(cooldownMs = (value.removeSuffix("s").toDouble() * 1000).toLong().coerceAtLeast(0))
                "permission" -> n.copy(permission = if (none) null else value)
                else -> { sender.say("Unknown option '$option'. Options: ${OPTIONS.keys.joinToString(", ")}"); return 0 }
            }
        } catch (e: Exception) {
            sender.say("Can't set $option to '$value': ${e.message ?: "invalid value"}.")
            return 0
        }
        put(updated)
        sender.say("Saved: ${n.id} $option = ${value.ifEmpty { "none" }}.")
        return 1
    }

    private fun equip(sender: CommandSender, id: String, slotName: String): Int {
        if (sender !is Player) { sender.say("Only a player can do that."); return 0 }
        val n = find(sender, id) ?: return 0
        val slot = when (slotName.lowercase()) {
            "hand", "main_hand", "mainhand" -> EquipmentSlot.HAND
            "off_hand", "offhand" -> EquipmentSlot.OFF_HAND
            "head", "helmet" -> EquipmentSlot.HEAD
            "chest", "chestplate" -> EquipmentSlot.CHEST
            "legs", "leggings" -> EquipmentSlot.LEGS
            "feet", "boots" -> EquipmentSlot.FEET
            else -> { sender.say("Unknown slot '$slotName'. Slots: hand, off_hand, head, chest, legs, feet."); return 0 }
        }
        sender.scheduler.run(plugin, {
            val item = sender.inventory.itemInMainHand
            val equipment = LinkedHashMap(n.equipment)
            if (item.type.isAir) equipment.remove(slot) else equipment[slot] = item.clone()
            put((npcs[n.id] ?: n).copy(equipment = equipment))
            sender.say(if (item.type.isAir) "Cleared ${n.id}'s ${slotName.lowercase()} slot." else "Saved: ${n.id} now has that item in ${slotName.lowercase()}.")
        }, null)
        return 1
    }

    private fun listActions(sender: CommandSender, id: String): Int {
        val n = find(sender, id) ?: return 0
        sender.sendMessage(Msg.line("Actions of ${n.id}", Msg.Tone.INFO))
        if (n.actions.isEmpty()) sender.sendMessage(Msg.detail("none: a right-click opens ${n.dialog?.let { "dialog $it" } ?: n.quest?.let { "quest $it" } ?: "nothing"}"))
        n.actions.forEachIndexed { i, a -> sender.sendMessage(Msg.detail("${i + 1}. $a")) }
        sender.sendMessage(Msg.command("/femmobs npc action ${n.id} add <action>", "message, command, console, sound, dialog, quest, close",
            fill = "/femmobs npc action ${n.id} add"))
        return 1
    }

    private fun editActions(sender: CommandSender, id: String, change: (List<String>) -> List<String>): Int {
        val n = find(sender, id) ?: return 0
        val updated = n.copy(actions = change(n.actions))
        npcs = LinkedHashMap(npcs).apply { put(n.id, updated) }
        save()
        return listActions(sender, n.id)
    }

    /**
     * Creates a FemMobs NPC for every FemQuests questline that doesn't have one yet, with `quest` set. Spot and look
     * come from the FancyNpcs NPC when FancyNpcs has it, else the quest file's `npc.location`; with [here], they
     * stand in a circle around the player instead (for a test server).
     */
    /**
     * Puts every FemQuests questline's NPC in its spot: an unplaced FemMobs NPC with that `quest:` (the bundled
     * ones) is moved there, keeping its skin and everything else; a questline with no FemMobs NPC at all gets a new
     * one. The spot is the FancyNpcs NPC's, else the quest file's npc.location, else (with `here`) a circle around
     * the player. Placed NPCs are never moved.
     */
    private fun importQuests(sender: CommandSender, here: Boolean): Int {
        if (!quests.available) { sender.say("FemQuests isn't running, so there are no questlines to import."); return 0 }
        val player = sender as? Player
        if (here && player == null) { sender.say("Only a player can place NPCs around themselves."); return 0 }
        val world = player?.world ?: Bukkit.getWorlds().first()
        val all = quests.questNpcs()
        val ownNpc = { line: String -> npcs.values.firstOrNull { it.quest.equals(line, ignoreCase = true) } }
        val alreadyPlaced = all.mapNotNull { it["questline"] as? String }.filter { ownNpc(it)?.placed == true }
        val wanted = all.filter { q -> (q["questline"] as? String)?.let { ownNpc(it)?.placed != true } == true }
        if (wanted.isEmpty()) { sender.say("Every questline's NPC is already placed (${alreadyPlaced.size}). Nothing to do."); return 1 }
        val taken = npcs.keys.toMutableSet()
        val changed = mutableListOf<NpcSpec>()
        val moved = mutableListOf<String>()
        val made = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        var fromFancy = 0
        val radius = (wanted.size * 1.6 / (2 * Math.PI)).coerceAtLeast(4.0)
        wanted.forEachIndexed { i, q ->
            val line = q["questline"] as String
            val location: Location = if (here) {
                val center = player!!.location
                val angle = 2 * Math.PI * i / wanted.size
                Location(world, center.x + radius * Math.cos(angle), center.y, center.z + radius * Math.sin(angle)).also { spot ->
                    spot.direction = center.toVector().subtract(spot.toVector())
                    spot.pitch = 0f
                }
            } else {
                (q["location"] as? Location)?.also { fromFancy++ } ?: parseSpot(q["locationText"] as? String, world)
                    // No spot: an existing NPC waits for movehere; a questline without one (daily quests) needs none.
                    ?: run { ownNpc(line)?.let { skipped += it.id }; return@forEachIndexed }
            }
            val existing = ownNpc(line)
            if (existing != null) {
                changed += existing.at(location)
                moved += existing.id
                return@forEachIndexed
            }
            val name = q["name"] as? String ?: line
            val id = uniqueId(plain(name), line, taken)
            taken += id
            made += id
            changed += NpcSpec(
                id = id, name = name, world = "", x = 0.0, y = 0.0, z = 0.0, yaw = 0f, pitch = 0f,
                skin = q["skin"] as? String,
                slim = q["slim"] == true,
                glowing = q["glowing"] == true,
                glowColor = (q["glowColor"] as? String)?.let { NamedTextColor.NAMES.value(it) },
                lookAtPlayers = q["lookAtPlayers"] as? Boolean ?: true,
                scale = (q["scale"] as? Number)?.toDouble()?.takeIf { it > 0 } ?: 1.0,
                quest = line,
            ).at(location)
        }
        putAll(changed)
        sender.say("Placed ${changed.size} quest NPC(s)" + (if (changed.isEmpty()) "." else ": ${changed.joinToString(", ") { it.id }}."))
        if (made.isNotEmpty()) sender.sendMessage(Msg.detail("New (the questline had no FemMobs NPC): ${made.joinToString(", ")}."))
        if (!here && changed.isNotEmpty()) sender.sendMessage(Msg.detail("$fromFancy at their FancyNpcs NPC, ${changed.size - fromFancy} at the quest file's npc.location. " +
            "Each appears when its chunk loads."))
        if (fromFancy > 0) sender.sendMessage(Msg.detail("The FancyNpcs NPCs still stand there too: remove them in FancyNpcs (/npc remove <name>) once these look right."))
        if (skipped.isNotEmpty()) sender.sendMessage(Msg.detail("No known spot, left unplaced: ${skipped.joinToString(", ")} " +
            "(stand where each should be and /femmobs npc movehere <id>, or /femmobs npc import quests here)."))
        if (alreadyPlaced.isNotEmpty()) sender.sendMessage(Msg.detail("${alreadyPlaced.size} already placed, left where they are."))
        return 1
    }

    /** "x, y, z" (the quest file's npc.location) as the middle of that block. */
    private fun parseSpot(text: String?, world: org.bukkit.World): Location? {
        val parts = text?.split(',', ' ')?.mapNotNull { it.trim().toDoubleOrNull() } ?: return null
        if (parts.size < 3) return null
        return Location(world, Math.floor(parts[0]) + 0.5, parts[1], Math.floor(parts[2]) + 0.5)
    }

    private fun uniqueId(name: String, questline: String, taken: Set<String>): String {
        val base = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(28).ifEmpty { questline.take(28) }
        if (base !in taken) return base
        if (questline !in taken) return questline.take(32)
        return generateSequence(2) { it + 1 }.map { "${base}_$it" }.first { it !in taken }
    }

    private fun listSkins(sender: CommandSender): Int {
        val files = skins.files()
        sender.sendMessage(Msg.line("Skin images (${files.size}) in plugins/FemMobs/skins/", Msg.Tone.INFO))
        if (files.isEmpty()) sender.sendMessage(Msg.detail("None. Drop a 64x64 skin .png there, then /femmobs npc set <id> skin <file>.png"))
        files.forEach { f ->
            val users = npcs.values.filter { it.skin.equals(f, true) || it.skin.equals("file:$f", true) }
            sender.sendMessage(Msg.detail(if (users.isEmpty()) "$f: not used"
                else "$f: " + users.joinToString(", ") { "${it.id} (${skins.status(it.skin!!, it.slim)})" }))
        }
        npcs.values.filter { n -> n.skin?.let { skins.isImage(it) && it.removePrefix("file:") !in files && !it.startsWith("http", true) } == true }
            .forEach { sender.sendMessage(Msg.detail("${it.id}: ${it.skin} is missing from the folder")) }
        return 1
    }

    companion object {
        const val TAG = "femmobs.npc"
        const val TAG_PREFIX = "femmobs.npc."
        private val ID = Regex("[A-Za-z0-9_-]{1,32}")
        private val OPTIONS = linkedMapOf(
            "name" to "", "skin" to "", "slim" to "", "type" to "", "show-name" to "", "description" to "",
            "look-at-players" to "", "look-distance" to "", "glowing" to "", "glow-color" to "", "scale" to "",
            "pose" to "", "collidable" to "", "dialog" to "", "quest" to "", "cooldown" to "", "permission" to "",
        )
    }
}

/**
 * Talks to FemQuests without a compile-time dependency (it's a separate plugin that may be missing): its plugin
 * class has `femMobsNpcTalk`, `femMobsOpenQuestline` and `femMobsQuestlines`, called by reflection.
 */
class QuestBridge(private val plugin: FemMobsPlugin) {
    private fun femQuests() = Bukkit.getPluginManager().getPlugin("FemQuests")?.takeIf { it.isEnabled }

    val available get() = femQuests()?.let { p -> p.javaClass.methods.any { it.name == "femMobsOpenQuestline" } } == true

    private fun call(name: String, vararg args: Any): Any? {
        val target = femQuests() ?: return null
        val method = target.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == args.size } ?: return null
        return runCatching { method.invoke(target, *args) }
            .onFailure { plugin.logger.log(Level.WARNING, "FemQuests call $name failed", it.cause ?: it) }.getOrNull()
    }

    /** For FemQuests `talk` objectives: the player talked to an NPC known by [refs]. */
    fun talk(player: Player, refs: Set<String>) { call("femMobsNpcTalk", player, refs) }

    /** Opens [questline]'s conversation. False if FemQuests isn't running or doesn't know it. */
    fun open(player: Player, questline: String): Boolean = call("femMobsOpenQuestline", player, questline) == true

    /** Every questline's NPC as FemQuests describes it (see FemQuestsPlugin.femMobsQuestNpcs). */
    @Suppress("UNCHECKED_CAST")
    fun questNpcs(): List<Map<String, Any?>> = (call("femMobsQuestNpcs") as? List<Map<String, Any?>>) ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    fun questlines(): List<String> = (call("femMobsQuestlines") as? Collection<String>)?.toList() ?: emptyList()
}
