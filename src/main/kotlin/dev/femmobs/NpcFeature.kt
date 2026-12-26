package dev.femmobs

import com.destroystokyo.paper.event.player.PlayerUseUnknownEntityEvent
import com.destroystokyo.paper.profile.ProfileProperty
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import dev.femmobs.proxy.NetworkStatus
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.datacomponent.item.ResolvableProfile
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.attribute.Attribute
import org.bukkit.command.CommandSender
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mannequin
import org.bukkit.entity.Player
import org.bukkit.entity.Pose
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.event.player.PlayerTeleportEvent
import io.papermc.paper.event.packet.PlayerChunkUnloadEvent
import org.bukkit.event.world.EntitiesLoadEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.scoreboard.Team
import org.bukkit.inventory.EquipmentSlot
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level

/**
 * NPCs, packet-only like FancyNpcs: no entity exists in the world (nothing ticks, saves or keeps chunks loaded).
 * Each player within [VIEW_DISTANCE] blocks is sent the NPC (a player by default, see [PacketNpc]) and sees it turn
 * to look at them. npcs.yml is the only truth. Right-clicking one runs its actions (or opens its dialog / FemQuests
 * questline) through [DialogFeature].
 */
class NpcFeature(private val plugin: FemMobsPlugin, dataFolder: File, private val dialogs: DialogFeature) : Listener {
    private val npcFile = File(dataFolder, "npcs.yml")
    private val npcStore = NpcStore(npcFile, plugin.logger)
    private val saveLock = Any()

    @Volatile private var npcs: Map<String, NpcSpec> = emptyMap()
        set(value) { field = value; zones = NpcZones.of(value.values, protectRadius) }
    /** `npcs.protect-radius`: the zone of quest NPCs that don't set their own. */
    @Volatile private var protectRadius = 0
    /** The protected spots around NPCs, always matching [npcs]. Read by [NpcProtection] from any region's thread. */
    @Volatile internal var zones: NpcZones = NpcZones.NONE
        private set

    /** NPC id → its packet entity, rebuilt on every change. Players' [View]s notice and resend it. */
    private val built = ConcurrentHashMap<String, PacketNpc>()
    /** Client entity id → NPC id, for clicks. */
    private val byEntityId = ConcurrentHashMap<Int, String>()
    /** What each online player currently has on screen. Only that player's own scheduler task touches it. */
    private val views = ConcurrentHashMap<UUID, View>()
    private val lastClick = ConcurrentHashMap<String, Long>()
    private var watchdog: ScheduledTask? = null
    private val quests get() = dialogs.quests
    /** Image skins (`miner.png`, URLs) → MineSkin textures; NPCs wearing one are rebuilt once it's ready. */
    private val skins = SkinService(plugin, dataFolder) { skin, slim ->
        // Called from the upload thread; building the NPC belongs on the server's own thread.
        Bukkit.getGlobalRegionScheduler().execute(plugin) {
            npcs.values.filter { it.skin == skin && it.slim == slim }.forEach(::rebuild)
        }
    }

    private class View(val player: Player) {
        val shown = HashMap<String, PacketNpc>()
        val facing = HashMap<String, Int>()
        /** The [PacketNpc.lineVersion] this player has of each NPC. */
        val lines = HashMap<String, Int>()
        /** NPCs glowing for this player because a quest of theirs is ready to turn in. */
        val glowing = HashSet<String>()
        /** Questlines (lowercase) with a quest ready to turn in, asked from FemQuests about once a second. */
        var ready: Set<String> = emptySet()
        var ticks = 0
        /** Set on a world change or respawn; the next tick removes every NPC and starts over. */
        @Volatile var reset = false
        /** Set on a teleport: the next tick removes every NPC and sends them again a moment later. */
        @Volatile var resend = false
        /** Chunks the client just dropped, from PlayerChunkUnloadEvent. NPCs in them must be removed: see [tick]. */
        val unloaded: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        @Volatile var waitUntil = System.currentTimeMillis() + JOIN_DELAY_MS
        /** When to drop each NPC's player list entry (see [PacketNpc.forgetEntry]). */
        val entryUntil = HashMap<PacketNpc, Long>()
        var task: ScheduledTask? = null
    }

    val count get() = npcs.size

    /** Every server's player count and maintenance, from FemMobs on the proxy; null until it's heard. */
    @Volatile private var network: NetworkStatus? = null
    @Volatile private var badStatusLogged = false

    /** The step-by-step chat menu (`/npc create`, `/npc edit`); its buttons run the commands below. */
    private val menu = NpcMenu(
        lookup = { id -> npcs[id] ?: npcs.values.firstOrNull { it.id.equals(id, true) } },
        skinFiles = { skins.files() },
        dialogIds = { dialogs.ids() },
        questsAvailable = { quests.available },
        questlines = { quests.questlines() },
    )

    init {
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin, NetworkStatus.CHANNEL) { _, _, data -> onNetworkStatus(data) }
        // "New dialog" in the menu: /dialog create <id> <npc> makes the dialog and gives it to the NPC.
        dialogs.onCreatedForNpc = { sender, npcId, dialogId ->
            val n = npcs[npcId] ?: npcs.values.firstOrNull { it.id.equals(npcId, true) }
            if (n == null) sender.reply("admin.npcs.unknown", "npc" to npcId)
            else { put(n.copy(dialog = dialogId)); sender.reply("admin.npcs.set", "npc" to n.id, "option" to "dialog", "value" to dialogId) }
        }
    }

    private fun onNetworkStatus(data: ByteArray) {
        val now = try { NetworkStatus.read(data) } catch (e: java.io.IOException) {
            if (!badStatusLogged) plugin.logger.warning("Unreadable server status from the proxy (is FemMobs the same version there?): ${e.message}")
            badStatusLogged = true
            return
        }
        val before = network
        if (now == before) return
        network = now
        for (npc in npcs.values) {
            val server = npc.server ?: continue
            if (now.server(server) != before?.server(server)) built[npc.id]?.describe(line(npc))
        }
    }

    /** The small line under the name: the NPC's server's status once the proxy has sent it, else its description. */
    private fun line(npc: NpcSpec): Component? {
        val status = npc.server?.let { network?.server(it) } ?: return npc.description?.let(::parse)
        return if (status.maintenance) Texts.parse("npc-server.maintenance", "server" to npc.server)
            else Texts.parse("npc-server.online", "server" to npc.server, "count" to status.players)
    }

    /** Draws [sender]'s menu again after a change to [id], if they have it open on that NPC. */
    private fun refreshMenu(sender: CommandSender, id: String) { if (sender is Player) menu.refresh(sender, id) }

    /** `npcs.glow-when-quest-ready` and its color, from config.yml. */
    @Volatile private var readyGlow = true
    @Volatile private var readyColor: NamedTextColor? = NamedTextColor.GOLD
    /** Bedrock players have no glowing outline shader, and touch clients tap/attack mannequins. */
    @Volatile private var bedrockReadyParticles = true
    @Volatile private var bedrockLeftClick = true

    // ---------------------------------------------------------------- loading

    fun load() {
        val glowBefore = readyGlow to readyColor
        readyGlow = plugin.config.getBoolean("npcs.glow-when-quest-ready", true)
        readyColor = plugin.config.getString("npcs.quest-ready-glow-color", "gold")?.lowercase()?.let { NamedTextColor.NAMES.value(it) }
        bedrockReadyParticles = plugin.config.getBoolean("npcs.bedrock-quest-ready-particles", true)
        bedrockLeftClick = plugin.config.getBoolean("npcs.bedrock-left-click", true)
        protectRadius = plugin.config.getInt("npcs.protect-radius", 5).coerceIn(0, NpcZones.MAX_RADIUS)
        // A new glow color means new teams for the quest NPCs.
        val glowChanged = glowBefore != (readyGlow to readyColor)
        // First start: the server's quest givers (names, skins, items), not placed yet.
        if (!npcFile.exists()) plugin.saveResource("npcs.yml", false)
        val loaded = npcStore.load()
        skins.folder.mkdirs()
        SkinService.BUNDLED.filter { !File(skins.folder, it).exists() }.forEach { plugin.saveResource("skins/$it", false) }
        skins.load()
        skins.preload(loaded.values.mapNotNull { n -> n.skin?.let { it to n.slim } })
        val old = npcs
        npcs = loaded
        // Rebuild what changed (or everything on the first load); drop NPCs that are gone.
        old.keys.filter { it !in loaded }.forEach(::despawn)
        loaded.values.filter { old[it.id] != it || built[it.id] == null || it.server != null || (glowChanged && it.quest != null) }.forEach(::rebuild)
        loaded.values.forEach { npc ->
            npc.dialog?.takeIf { !dialogs.has(it) }?.let { plugin.logger.warning("NPC '${npc.id}' uses unknown dialog '$it'") }
        }
        Bukkit.getOnlinePlayers().forEach(::watch)
        // Joining starts a view; this catches anyone who ended up without one, who'd see no NPCs until they rejoined.
        if (watchdog == null) watchdog = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { Bukkit.getOnlinePlayers().forEach(::watch) }, 20L, 20L)
    }

    fun shutdown() {
        watchdog?.cancel()
        watchdog = null
        skins.shutdown()
        // Take them off everyone's screen (matters for a plugin reload; on a stop the clients disconnect anyway).
        for ((uuid, view) in views) {
            runCatching { view.task?.cancel() }
            val player = Bukkit.getPlayer(uuid) ?: continue
            view.shown.values.forEach { runCatching { it.hide(player) } }
        }
        views.clear()
        built.clear()
        byEntityId.clear()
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
        added.forEach(::rebuild)
    }

    private fun put(npc: NpcSpec) {
        npcs = LinkedHashMap(npcs).apply { put(npc.id, npc) }
        save()
        rebuild(npc)
    }

    // ---------------------------------------------------------------- packet entities

    /** Same UUID every time, so scoreboard teams (glow color, no pushing) keep their entry. */
    private fun uuidOf(id: String): UUID = UUID.nameUUIDFromBytes("femmobs-npc:$id".toByteArray())

    private fun despawn(id: String) {
        built.remove(id)?.let { byEntityId.remove(it.id) }
        val entry = uuidOf(id).toString()
        Bukkit.getGlobalRegionScheduler().execute(plugin) { runCatching { npcTeamOf(entry)?.removeEntry(entry) } }
    }

    /** Makes the NPC's packet entity from its current settings. Players see the new one within a few ticks. */
    private fun rebuild(npc: NpcSpec) {
        val location = npc.location()
        if (location == null) { despawn(npc.id); return }
        val made = runCatching { PacketNpc.create(npc, location, uuidOf(npc.id), playerLook(npc)) { configure(it, npc) } }
            .onFailure { plugin.logger.log(Level.WARNING, "Could not build NPC '${npc.id}' (${npc.type})", it) }.getOrNull()
        if (made == null) { despawn(npc.id); return }
        built.put(npc.id, made)?.let { byEntityId.remove(it.id) }
        byEntityId[made.id] = npc.id
        val entry = uuidOf(npc.id).toString()
        // A player-shaped NPC brings its own team with it.
        Bukkit.getGlobalRegionScheduler().execute(plugin) {
            runCatching { if (made.hasEntry) npcTeamOf(entry)?.removeEntry(entry) else team(npc, entry) }
        }
    }

    /**
     * How the NPC looks as a player, or null when it's another entity: another `type`, or a mannequin with a line
     * under its name (`description`, `server`), which players don't have.
     */
    private fun playerLook(npc: NpcSpec): PlayerLook? {
        if (npc.type != EntityType.MANNEQUIN || npc.description != null || npc.server != null) return null
        return PlayerLook(playerSkin(npc), parse(npc.name), teamColor(npc))
    }

    private fun playerSkin(npc: NpcSpec): SkinService.Texture? {
        val skin = npc.skin ?: return null
        if (skins.isImage(skin)) return skins.texture(skin, npc.slim)
        if (skin.startsWith("texture:")) {
            val parts = skin.removePrefix("texture:").split(':')
            return SkinService.Texture(parts[0], parts.getOrNull(1)?.takeIf { it.isNotBlank() })
        }
        return skins.ofPlayer(skin, npc.slim)
    }

    /** The color it glows in: its own, or the quest-ready color (for one player at a time). */
    private fun teamColor(npc: NpcSpec): NamedTextColor? =
        npc.glowColor?.takeIf { npc.glowing } ?: readyColor?.takeIf { readyGlow && npc.quest != null && !npc.glowing }

    private fun configure(entity: Entity, npc: NpcSpec) {
        entity.isSilent = true
        if (entity !is Player) {
            val name = parse(npc.name)
            entity.customName(name)
            entity.isCustomNameVisible = npc.showName && PlainTextComponentSerializer.plainText().serialize(name).isNotBlank()
        }
        if (entity is LivingEntity) {
            entity.getAttribute(Attribute.SCALE)?.baseValue = npc.scale.coerceIn(0.0625, 16.0)
            entity.equipment?.let { eq -> npc.equipment.forEach { (slot, item) -> eq.setItem(slot, item.clone(), true) } }
        }
        if (npc.glowing) entity.isGlowing = true
        npc.pose?.let { pose -> runCatching { entity.setPose(pose, true) } }
        if (entity is Mannequin) {
            runCatching { entity.profile = profile(npc) }.onFailure { plugin.logger.warning("NPC '${npc.id}': bad skin '${npc.skin}': ${it.message}") }
            runCatching { entity.isImmovable = true }
            runCatching { entity.description = line(npc) }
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
            // An image: the default look until MineSkin's texture is ready, then the NPC is rebuilt with it.
            skins.isImage(skin) -> {
                val texture = skins.texture(skin, npc.slim) ?: return Mannequin.defaultProfile()
                builder.addProperty(ProfileProperty("textures", texture.value, texture.signature))
            }
            else -> builder.name(skin)
        }
        if (npc.slim) builder.skinPatch { it.model(org.bukkit.profile.PlayerTextures.SkinModel.SLIM) }
        return builder.build()
    }

    private fun npcTeamOf(entry: String) =
        Bukkit.getScoreboardManager().mainScoreboard.getEntryTeam(entry)?.takeIf { it.name.startsWith(TEAM) }

    /**
     * Glow color and "don't push players around" both come from a scoreboard team (the client decides pushing).
     * The teams are FemMobs NPCs' own, so event mobs' glow teams are left alone.
     */
    private fun team(npc: NpcSpec, entry: String) {
        val board = Bukkit.getScoreboardManager().mainScoreboard
        val color = teamColor(npc)
        val wanted = if (color == null && npc.collidable) null
            else TEAM + (color?.let { "_$it" } ?: "") + if (npc.collidable) "_solid" else ""
        npcTeamOf(entry)?.takeIf { it.name != wanted }?.removeEntry(entry)
        if (wanted == null) return
        val team = board.getTeam(wanted) ?: board.registerNewTeam(wanted).also { t ->
            color?.let { t.color(it) }
            t.setOption(Team.Option.COLLISION_RULE, if (npc.collidable) Team.OptionStatus.ALWAYS else Team.OptionStatus.NEVER)
        }
        if (!team.hasEntry(entry)) team.addEntry(entry)
    }

    /** Starts showing NPCs to [player]: a small task on the player's own scheduler, every 4 ticks. */
    private fun watch(player: Player) {
        val uuid = player.uniqueId
        val old = views[uuid]
        if (old != null && old.player === player && old.task?.isCancelled != true) return
        old?.task?.cancel()
        val view = View(player)
        views[uuid] = view
        view.task = player.scheduler.runAtFixedRate(plugin, { tick(player, view) }, { views.remove(uuid, view) }, 5L, 4L)
        if (view.task == null) views.remove(uuid, view)
    }

    /**
     * Never forget a shown NPC without [PacketNpc.hide]: a client keeps its entities when a chunk unloads and on a
     * respawn in the same dimension. A leftover copy blocks the NPC once it's rebuilt (new entity id, same UUID),
     * because clients ignore a second entity with a UUID they already have.
     */
    private fun tick(player: Player, view: View) {
        val now = System.currentTimeMillis()
        if (view.reset) {
            // After a world change the client has none of them and ignores the removes; after a respawn it may.
            view.shown.values.forEach { it.hide(player) }
            view.shown.clear(); view.facing.clear(); view.glowing.clear(); view.reset = false
            view.waitUntil = now + 1000
        }
        if (view.resend) {
            // A teleport: take them all off screen and send them fresh once the new chunks have arrived.
            view.resend = false
            view.shown.values.forEach { it.hide(player) }
            view.shown.clear(); view.facing.clear(); view.glowing.clear()
            view.waitUntil = maxOf(view.waitUntil, now + 500)
        }
        if (view.unloaded.isNotEmpty()) {
            // Take the NPCs in dropped chunks off the client; they're shown again when their chunk is back.
            val dropped = HashSet(view.unloaded)
            view.unloaded.removeAll(dropped)
            view.shown.entries.removeIf { (id, n) ->
                (n.chunkKey in dropped).also { if (it) { n.hide(player); view.facing.remove(id); view.glowing.remove(id) } }
            }
        }
        if (now < view.waitUntil) return
        val loc = player.location
        val world = loc.world.name
        fun near(n: PacketNpc) = n.world == world &&
            (n.x - loc.x).let { it * it } + (n.y - loc.y).let { it * it } + (n.z - loc.z).let { it * it } <= VIEW_DISTANCE_SQ

        val gone = view.shown.entries.iterator()
        while (gone.hasNext()) {
            val (id, shown) = gone.next()
            if (built[id] === shown && near(shown) && player.isChunkSent(shown.chunkKey)) continue
            shown.hide(player)
            gone.remove()
            view.facing.remove(id)
            view.glowing.remove(id)
        }
        for ((id, npc) in built) {
            // Only once the client has the NPC's chunk: an entity sent before its chunk can be lost.
            if (id in view.shown || !near(npc) || !player.isChunkSent(npc.chunkKey)) continue
            npc.show(player)
            view.shown[id] = npc
            if (npc.hasEntry) view.entryUntil[npc] = now + ENTRY_MS
            view.lines[id] = -1 // it may have changed while it was being sent
            view.glowing.remove(id)
        }

        if (view.entryUntil.isNotEmpty()) view.entryUntil.entries.removeIf { (npc, until) ->
            (now >= until).also { due -> if (due && view.shown[npc.spec.id] === npc) npc.forgetEntry(player) }
        }

        // Quest NPCs with a quest ready to turn in glow for this player, so they're easy to find.
        val pulse = view.ticks++ % 5 == 0
        if (pulse) view.ready = if (readyGlow) quests.ready(player) else emptySet()
        val bedrock = Bedrock.isBedrock(player)
        for ((id, npc) in view.shown) {
            val lineVersion = npc.lineVersion
            if (npc.spec.server != null && view.lines.put(id, lineVersion) != lineVersion) npc.sendLine(player)
            val quest = npc.spec.quest
            val questReady = quest != null && quest.lowercase() in view.ready
            val wantGlow = questReady && !npc.spec.glowing
            if (wantGlow != (id in view.glowing)) {
                npc.glow(player, wantGlow)
                if (wantGlow) view.glowing += id else view.glowing -= id
            }
            // Bedrock has no glowing outline effect: show a per-player colored particle cue above ready quest NPCs.
            if (questReady && pulse && bedrock && bedrockReadyParticles) showBedrockReadyCue(player, npc)
        }

        // Each player sees the NPC look at them (it's their own copy), back to its own facing when they walk off.
        val eye = player.eyeLocation
        val spectator = player.gameMode == org.bukkit.GameMode.SPECTATOR
        for ((id, npc) in view.shown) {
            val spec = npc.spec
            if (!spec.lookAtPlayers) continue
            val dx = eye.x - npc.x; val dz = eye.z - npc.z; val dy = eye.y - (npc.y + npc.eyeHeight)
            val inRange = !spectator && dx * dx + dy * dy + dz * dz <= spec.lookDistance * spec.lookDistance
            val yaw = if (inRange) Math.toDegrees(Math.atan2(-dx, dz)).toFloat() else spec.yaw
            val pitch = if (inRange) (-Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)))).toFloat() else spec.pitch
            val packed = (PacketNpc.angle(yaw).toInt() and 0xff) shl 8 or (PacketNpc.angle(pitch).toInt() and 0xff)
            val last = view.facing[id]
            if (last == packed || (last == null && !inRange)) continue
            view.facing[id] = packed
            npc.look(player, yaw, pitch)
        }
    }

    /** Per-player colored sparkle above [npc] so Bedrock players see quest-ready NPCs without glowing outlines. */
    private fun showBedrockReadyCue(player: Player, npc: PacketNpc) {
        val rgb = (readyColor ?: NamedTextColor.GOLD).value()
        val dust = org.bukkit.Particle.DustOptions(org.bukkit.Color.fromRGB(rgb), 1.3f)
        val y = npc.y + npc.eyeHeight + 0.55
        player.spawnParticle(org.bukkit.Particle.DUST, npc.x, y, npc.z, 5, 0.25, 0.15, 0.25, 0.0, dust)
        player.spawnParticle(org.bukkit.Particle.END_ROD, npc.x, y + 0.1, npc.z, 1, 0.15, 0.1, 0.15, 0.01)
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) = watch(event.player)

    @EventHandler
    fun onWorldChange(event: PlayerChangedWorldEvent) { views[event.player.uniqueId]?.reset = true }

    @EventHandler
    fun onRespawn(event: PlayerRespawnEvent) { views[event.player.uniqueId]?.reset = true }

    /** Same-world teleports: the NPCs near the player are sent again once the new spot's chunks are there. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTeleport(event: PlayerTeleportEvent) {
        if (event.from.world != event.to.world) return
        views[event.player.uniqueId]?.resend = true
    }

    @EventHandler
    fun onChunkUnload(event: PlayerChunkUnloadEvent) { views[event.player.uniqueId]?.unloaded?.add(event.chunk.chunkKey) }

    /** NPCs in a world that wasn't loaded yet (e.g. a Multiverse world loaded after FemMobs) are built now. */
    @EventHandler
    fun onWorldLoad(event: WorldLoadEvent) {
        val name = event.world.name
        npcs.values.filter { it.world == name && built[it.id] == null }.forEach(::rebuild)
    }

    /** Old versions spawned real entities; any left over (shouldn't happen, they weren't saved) is removed. */
    @EventHandler
    fun onEntitiesLoad(event: EntitiesLoadEvent) {
        event.entities.filter { TAG in it.scoreboardTags }.forEach { e -> e.scheduler.run(plugin, { e.remove() }, null) }
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        views.remove(event.player.uniqueId)?.task?.let { runCatching { it.cancel() } }
        lastClick.keys.removeIf { it.startsWith(event.player.uniqueId.toString()) }
    }

    // ---------------------------------------------------------------- clicking

    /** NPCs aren't real entities, so a click on one reaches the server as an unknown entity id. */
    @EventHandler
    fun onUseUnknownEntity(event: PlayerUseUnknownEntityEvent) {
        val id = byEntityId[event.entityId] ?: return
        // Right-clicks fire for both hands; ignore the off-hand copy. On Bedrock (touch/controller), tapping a
        // mannequin often sends an attack packet instead of interact, so allow left-clicks for Bedrock players.
        if (event.isAttack) {
            if (!bedrockLeftClick || !Bedrock.isBedrock(event.player)) return
        } else if (event.hand != EquipmentSlot.HAND) return
        val npc = npcs[id] ?: return
        val player = event.player
        val loc = player.location
        // A hacked client could send any id: only count clicks from about arm's reach.
        val reach = 6.0 + 2 * npc.scale
        if (loc.world.name != npc.world || (loc.x - npc.x).let { it * it } + (loc.y - npc.y).let { it * it } + (loc.z - npc.z).let { it * it } > reach * reach) return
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
                npc.server != null -> listOf("server ${npc.server}")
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
            "server" -> network?.servers()?.keys.orEmpty().sorted() + "none"
            "show-name", "look-at-players", "glowing", "collidable", "slim" -> listOf("true", "false")
            "skin" -> skins.files() + Bukkit.getOnlinePlayers().map { it.name } + "none"
            "permission", "description" -> listOf("none")
            "protect" -> listOf("default", "off", "3", "5", "8")
            else -> emptyList()
        }
        values.filter { it.lowercase().startsWith(b.remainingLowerCase) }.forEach(b::suggest)
        b.buildFuture()
    }
    private val stepSuggestions = SuggestionProvider<CommandSourceStack> { _, b ->
        (NpcMenu.Step.entries.map { it.name.lowercase() } + "close").filter { it.startsWith(b.remainingLowerCase) }.forEach(b::suggest); b.buildFuture()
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
        .then(Commands.literal("edit").then(Commands.argument("id", StringArgumentType.word()).suggests(npcSuggestions)
            .executes { ctx -> edit(ctx.sender, ctx.str("id"), null) }
            .then(Commands.argument("step", StringArgumentType.word()).suggests(stepSuggestions)
                .executes { ctx -> edit(ctx.sender, ctx.str("id"), ctx.str("step")) })))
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
        .then(Commands.literal("debug")
            .executes { ctx ->
                val self = ctx.sender as? Player
                if (self == null) { ctx.sender.reply("admin.npcs.debug-who", "command" to "/npc debug <player>"); 0 } else debug(ctx.sender, self.name)
            }
            .then(Commands.argument("player", StringArgumentType.string())
            .suggests { _, b ->
                Bukkit.getOnlinePlayers().map { it.name }.filter { it.lowercase().startsWith(b.remainingLowerCase.removePrefix("\"")) }
                    .forEach { b.suggest(StringArgumentType.escapeIfRequired(it)) }
                b.buildFuture()
            }
            .executes { ctx -> debug(ctx.sender, ctx.str("player")) }))
        .then(Commands.literal("import").then(Commands.literal("quests")
            .executes { ctx -> importQuests(ctx.sender, false) }
            .then(Commands.literal("here").executes { ctx -> importQuests(ctx.sender, true) })))

    private fun help(sender: CommandSender) {
        sender.sendMessage(Msg.text("admin.npcs.title", "count" to npcs.size, tone = Msg.Tone.INFO))
        listOf(
            "/npc create <id> [name]" to "admin.npcs.help-create",
            "/npc edit <id>" to "admin.npcs.help-edit",
            "/npc set <id> <option> <value>" to "admin.npcs.help-set",
            "/npc equip <id> <slot>" to "admin.npcs.help-equip",
            "/npc action <id> add <action>" to "admin.npcs.help-action",
            "/npc movehere <id>" to "admin.npcs.help-movehere",
            "/npc info <id>" to "admin.npcs.help-info",
            "/npc list" to "admin.npcs.help-list",
            "/npc copy <id> <new id>" to "admin.npcs.help-copy",
            "/npc remove <id>" to "admin.npcs.help-remove",
            "/npc import quests [here]" to "admin.npcs.help-import",
            "/npc skins" to "admin.npcs.help-skins",
            "/npc debug [player]" to "admin.npcs.help-debug",
        ).forEach { (c, key) -> sender.sendMessage(Msg.commandText(c, key)) }
        if (!quests.available) sender.sendMessage(Msg.detailText("admin.npcs.no-femquests-help"))
    }

    private fun find(sender: CommandSender, id: String): NpcSpec? =
        npcs[id] ?: npcs.values.firstOrNull { it.id.equals(id, true) } ?: run { sender.reply("admin.npcs.unknown", "npc" to id); null }

    /** Uses a Bedrock admin's active skin texture property (if present) instead of their prefixed Floodgate name. */
    private fun defaultSkinOf(player: Player): String? {
        if (!Bedrock.isBedrock(player)) return player.name
        val prop = player.playerProfile.properties.firstOrNull { it.name == "textures" && it.value.isNotBlank() } ?: return null
        return formatTextureSkin(prop.value, prop.signature)
    }

    private fun create(sender: CommandSender, id: String, name: String?): Int {
        if (sender !is Player) { sender.reply("admin.npcs.create-only-players"); return 0 }
        if (!ID.matches(id)) { sender.reply("admin.npcs.bad-id"); return 0 }
        if (npcs.keys.any { it.equals(id, true) }) { sender.reply("admin.npcs.exists", "npc" to id); return 0 }
        val npc = NpcSpec(id = id.lowercase(), name = name ?: id, skin = defaultSkinOf(sender), world = "", x = 0.0, y = 0.0, z = 0.0, yaw = 0f, pitch = 0f)
            .at(sender.location)
        put(npc)
        sender.reply("admin.npcs.created", "npc" to npc.id, "command" to "/npc edit ${npc.id}")
        menu.show(sender, npc.id, NpcMenu.Step.LOOK)
        return 1
    }

    private fun edit(sender: CommandSender, id: String, step: String?): Int {
        if (sender !is Player) { sender.reply("admin.traders.only-players"); return 0 }
        if (step.equals("close", true)) { menu.close(sender); sender.reply("admin.npcs.menu.closed", "npc" to id, "command" to "/npc edit $id"); return 1 }
        val n = find(sender, id) ?: return 0
        val at = step?.let { s -> NpcMenu.Step.entries.firstOrNull { it.name.equals(s, true) } ?: run {
            sender.reply("admin.npcs.menu.unknown-step", "step" to s, "steps" to NpcMenu.Step.entries.joinToString(", ") { it.name.lowercase() }); return 0
        } }
        menu.show(sender, n.id, at)
        return 1
    }

    private fun remove(sender: CommandSender, id: String): Int {
        val npc = find(sender, id) ?: return 0
        npcs = LinkedHashMap(npcs).apply { remove(npc.id) }
        despawn(npc.id)
        menu.forget(npc.id)
        save()
        sender.reply("admin.npcs.deleted", "npc" to npc.id)
        return 1
    }

    private fun list(sender: CommandSender): Int {
        if (npcs.isEmpty()) { sender.reply("admin.npcs.none", "command" to "/npc create <id>"); return 1 }
        sender.sendMessage(Msg.text("admin.npcs.title", "count" to npcs.size, tone = Msg.Tone.INFO))
        npcs.values.sortedBy { it.id }.forEach { n ->
            val does = listOfNotNull(n.dialog?.let { t("admin.npcs.does-dialog", "dialog" to it) }, n.quest?.let { t("admin.npcs.does-quest", "quest" to it) },
                n.server?.let { t("admin.npcs.does-server", "server" to it) },
                n.actions.size.takeIf { it > 0 }?.let { t("admin.npcs.does-actions", "count" to it) }).joinToString(", ").ifEmpty { t("admin.npcs.does-nothing") }
            val where = if (n.placed) "${n.world} ${n.x.toInt()} ${n.y.toInt()} ${n.z.toInt()}" else t("admin.npcs.not-placed")
            val viewers = views.values.count { n.id in it.shown }
            val (tag, color) = when {
                !n.placed -> t("admin.npcs.not-placed") to Msg.ERROR_COLOR
                built[n.id] == null -> t("admin.npcs.world-not-loaded") to Msg.ERROR_COLOR
                viewers > 0 -> t("admin.npcs.seen-by", "count" to viewers) to Msg.SUCCESS_COLOR
                else -> t("admin.npcs.placed") to Msg.SUCCESS_COLOR
            }
            sender.sendMessage(Msg.entry(n.id, "${plain(n.name)} · $where · $does",
                if (n.placed) "/npc info ${n.id}" else "/npc movehere ${n.id}", run = true,
                hover = t(if (n.placed) "admin.npcs.click-details" else "admin.npcs.click-place"), tag = tag, tagColor = color))
        }
        return 1
    }

    private fun info(sender: CommandSender, id: String): Int {
        val n = find(sender, id) ?: return 0
        sender.sendMessage(Msg.text("admin.npcs.info-title", "npc" to n.id, tone = Msg.Tone.INFO))
        val none = t("admin.bedrock.none")
        // The labels are the option names of /npc set, so they stay as they are.
        listOf(
            "name" to n.name, "type" to n.type.name.lowercase(), "skin" to (n.skin ?: t("admin.npcs.skin-default")) + if (n.slim) t("admin.npcs.skin-slim") else "",
            "location" to if (!n.placed) t("admin.npcs.info-not-placed", "command" to "/npc movehere ${n.id}")
                else "${n.world} ${"%.1f".format(n.x)} ${"%.1f".format(n.y)} ${"%.1f".format(n.z)}",
            "show-name" to "${n.showName}", "description" to (n.description ?: none),
            "look-at-players" to t("admin.npcs.info-look", "on" to n.lookAtPlayers, "distance" to n.lookDistance),
            "glowing" to "${n.glowing}${n.glowColor?.let { " ($it)" } ?: ""}", "scale" to "${n.scale}",
            "pose" to (n.pose?.name?.lowercase() ?: t("admin.npcs.pose-standing")), "collidable" to "${n.collidable}",
            "equipment" to n.equipment.entries.joinToString { (slot, item) -> "${NpcStore.slotName(slot)}: ${item.type.name.lowercase()}" }.ifEmpty { none },
            "dialog" to (n.dialog ?: none), "quest" to (n.quest ?: none), "server" to (n.server?.let(::serverInfo) ?: none),
            "actions" to if (n.actions.isEmpty()) t("admin.npcs.info-no-actions") else n.actions.joinToString(" | "),
            "cooldown" to "${n.cooldownMs / 1000.0}s", "permission" to (n.permission ?: none),
            "protect" to protectInfo(n),
        ).forEach { (k, v) -> sender.sendMessage(Msg.detail("$k: $v")) }
        return 1
    }

    /** "smp (7 online)", "smp (in maintenance)", or why there's no status. */
    private fun serverInfo(server: String): String {
        val now = network ?: return t("admin.npcs.server-not-heard", "server" to server)
        val status = now.server(server) ?: return t("admin.npcs.server-unknown", "server" to server)
        return if (status.maintenance) t("admin.npcs.server-maintenance", "server" to server)
            else t("admin.npcs.server-online", "server" to server, "count" to status.players)
    }

    private fun protectInfo(n: NpcSpec): String {
        val radius = NpcZones.radiusOf(n, protectRadius)
        return if (radius == 0) t("admin.npcs.protect-off") else t("admin.npcs.protect-blocks", "blocks" to radius)
    }

    private fun moveHere(sender: CommandSender, id: String): Int {
        if (sender !is Player) { sender.reply("admin.traders.only-players"); return 0 }
        val n = find(sender, id) ?: return 0
        put(n.at(sender.location))
        sender.reply("admin.npcs.moved", "npc" to n.id)
        refreshMenu(sender, n.id)
        return 1
    }

    private fun teleport(sender: CommandSender, id: String): Int {
        if (sender !is Player) { sender.reply("admin.traders.only-players"); return 0 }
        val n = find(sender, id) ?: return 0
        val loc = n.location() ?: run {
            if (!n.placed) sender.reply("admin.npcs.tp-not-placed", "npc" to n.id, "command" to "/npc movehere ${n.id}")
            else sender.reply("admin.npcs.tp-world-not-loaded", "npc" to n.id, "world" to n.world)
            return 0
        }
        sender.teleportAsync(loc)
        return 1
    }

    private fun copy(sender: CommandSender, id: String, newId: String): Int {
        if (sender !is Player) { sender.reply("admin.traders.only-players"); return 0 }
        val n = find(sender, id) ?: return 0
        if (!ID.matches(newId) || npcs.keys.any { it.equals(newId, true) }) { sender.reply("admin.npcs.copy-bad-id", "npc" to newId); return 0 }
        put(n.copy(id = newId.lowercase()).at(sender.location))
        sender.reply("admin.npcs.copied", "npc" to newId.lowercase(), "from" to n.id)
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
                "dialog" -> n.copy(dialog = if (none) null else value).also { if (!none && !dialogs.has(value)) sender.reply("admin.npcs.note-no-dialog", "dialog" to value) }
                "quest" -> n.copy(quest = if (none) null else value).also {
                    if (!none && quests.available && quests.questlines().none { q -> q.equals(value, true) }) sender.reply("admin.npcs.note-no-questline", "quest" to value)
                }
                "server" -> n.copy(server = if (none) null else value)
                "cooldown" -> n.copy(cooldownMs = (value.removeSuffix("s").toDouble() * 1000).toLong().coerceAtLeast(0))
                "permission" -> n.copy(permission = if (none) null else value)
                "protect" -> n.copy(protect = when {
                    value.equals("default", true) -> null
                    none -> 0
                    else -> value.toInt().also { require(it in 0..NpcZones.MAX_RADIUS) { "use 0 to ${NpcZones.MAX_RADIUS}" } }
                })
                else -> { sender.reply("admin.npcs.unknown-option", "option" to option, "options" to OPTIONS.keys.joinToString(", ")); return 0 }
            }
        } catch (e: Exception) {
            sender.reply("admin.npcs.bad-value", "option" to option, "value" to value, "error" to (e.message ?: t("admin.npcs.invalid-value")))
            return 0
        }
        put(updated)
        sender.reply("admin.npcs.set", "npc" to n.id, "option" to option, "value" to value.ifEmpty { t("admin.bedrock.none") })
        refreshMenu(sender, n.id)
        return 1
    }

    private fun equip(sender: CommandSender, id: String, slotName: String): Int {
        if (sender !is Player) { sender.reply("admin.traders.only-players"); return 0 }
        val n = find(sender, id) ?: return 0
        val slot = when (slotName.lowercase()) {
            "hand", "main_hand", "mainhand" -> EquipmentSlot.HAND
            "off_hand", "offhand" -> EquipmentSlot.OFF_HAND
            "head", "helmet" -> EquipmentSlot.HEAD
            "chest", "chestplate" -> EquipmentSlot.CHEST
            "legs", "leggings" -> EquipmentSlot.LEGS
            "feet", "boots" -> EquipmentSlot.FEET
            else -> { sender.reply("admin.npcs.unknown-slot", "slot" to slotName, "slots" to "hand, off_hand, head, chest, legs, feet"); return 0 }
        }
        sender.scheduler.run(plugin, task@{
            val item = sender.inventory.itemInMainHand
            // The NPC as it is now (it may have changed since the command was typed); gone if it was removed meanwhile.
            val current = npcs[n.id] ?: run { sender.reply("admin.npcs.gone", "npc" to n.id); return@task }
            val equipment = LinkedHashMap(current.equipment)
            if (item.type.isAir) equipment.remove(slot) else equipment[slot] = item.clone()
            put(current.copy(equipment = equipment))
            if (item.type.isAir) sender.reply("admin.npcs.slot-cleared", "npc" to n.id, "slot" to slotName.lowercase())
            else sender.reply("admin.npcs.slot-set", "npc" to n.id, "slot" to slotName.lowercase())
            menu.refresh(sender, n.id)
        }, null)
        return 1
    }

    private fun listActions(sender: CommandSender, id: String): Int {
        val n = find(sender, id) ?: return 0
        sender.sendMessage(Msg.text("admin.npcs.actions-title", "npc" to n.id, tone = Msg.Tone.INFO))
        if (n.actions.isEmpty()) sender.sendMessage(Msg.detailText("admin.npcs.actions-none", "opens" to (n.dialog?.let { t("admin.npcs.does-dialog", "dialog" to it) }
            ?: n.quest?.let { t("admin.npcs.does-quest", "quest" to it) } ?: n.server?.let { t("admin.npcs.does-server", "server" to it) } ?: t("admin.events.nothing"))))
        n.actions.forEachIndexed { i, a -> sender.sendMessage(Msg.detail("${i + 1}. $a")) }
        sender.sendMessage(Msg.commandText("/npc action ${n.id} add <action>", "admin.npcs.actions-add", fill = "/npc action ${n.id} add"))
        return 1
    }

    private fun editActions(sender: CommandSender, id: String, change: (List<String>) -> List<String>): Int {
        val n = find(sender, id) ?: return 0
        val updated = n.copy(actions = change(n.actions))
        npcs = LinkedHashMap(npcs).apply { put(n.id, updated) }
        save()
        if (sender is Player && menu.isOpen(sender, n.id)) { menu.refresh(sender, n.id); return 1 }
        return listActions(sender, n.id)
    }

    /**
     * Puts every FemQuests questline's NPC in its spot: an unplaced FemMobs NPC with that `quest:` (the bundled
     * ones) is moved there, keeping its skin and everything else; a questline with no FemMobs NPC at all gets a new
     * one. The spot is the FancyNpcs NPC's, else the quest file's npc.location, else (with `here`) a circle around
     * the player. Placed NPCs are never moved.
     */
    private fun importQuests(sender: CommandSender, here: Boolean): Int {
        if (!quests.available) { sender.reply("admin.npcs.import-no-femquests"); return 0 }
        val player = sender as? Player
        if (here && player == null) { sender.reply("admin.npcs.import-only-players"); return 0 }
        val world = player?.world ?: plugin.mainWorld()
        val all = quests.questNpcs()
        val ownNpc = { line: String -> npcs.values.firstOrNull { it.quest.equals(line, ignoreCase = true) } }
        val alreadyPlaced = all.mapNotNull { it["questline"] as? String }.filter { ownNpc(it)?.placed == true }
        val wanted = all.filter { q -> (q["questline"] as? String)?.let { ownNpc(it)?.placed != true } == true }
        if (wanted.isEmpty()) { sender.reply("admin.npcs.import-all-placed", "count" to alreadyPlaced.size); return 1 }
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
        if (changed.isEmpty()) sender.reply("admin.npcs.import-placed-none")
        else sender.reply("admin.npcs.import-placed", "count" to changed.size, "npcs" to changed.joinToString(", ") { it.id })
        if (made.isNotEmpty()) sender.sendMessage(Msg.detailText("admin.npcs.import-new", "npcs" to made.joinToString(", ")))
        if (!here && changed.isNotEmpty()) sender.sendMessage(Msg.detailText("admin.npcs.import-where", "fancy" to fromFancy, "file" to changed.size - fromFancy))
        if (fromFancy > 0) sender.sendMessage(Msg.detailText("admin.npcs.import-fancy-left", "command" to "/npc remove <name>"))
        if (skipped.isNotEmpty()) sender.sendMessage(Msg.detailText("admin.npcs.import-skipped", "npcs" to skipped.joinToString(", "),
            "movehere" to "/npc movehere <id>", "here" to "/npc import quests here"))
        if (alreadyPlaced.isNotEmpty()) sender.sendMessage(Msg.detailText("admin.npcs.import-already", "count" to alreadyPlaced.size))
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

    /** Why [name] can or can't see the NPCs around them, and saved NPCs nobody can see (wrong world, not built). */
    private fun debug(sender: CommandSender, name: String): Int {
        val player = Bukkit.getPlayerExact(name) ?: Bukkit.getOnlinePlayers().firstOrNull { it.name.equals(name, true) }
            ?: run { sender.reply("admin.npcs.not-online", "player" to name); return 0 }
        val view = views[player.uniqueId]
        val loc = player.location
        val now = System.currentTimeMillis()
        sender.sendMessage(Msg.text("admin.npcs.debug-title", "player" to player.name, tone = Msg.Tone.INFO))
        sender.sendMessage(Msg.detailText("admin.npcs.debug-client", "client" to Bedrock.describe(player)))
        if (view == null) sender.sendMessage(Msg.detailText("admin.npcs.debug-no-view"))
        else sender.sendMessage(Msg.detail("view: ${if (view.task?.isCancelled == true) "STOPPED" else "running"}, showing ${view.shown.size}, " +
            "waiting ${((view.waitUntil - now).coerceAtLeast(0)) / 1000.0}s, reset ${view.reset}, resend ${view.resend}"))
        sender.sendMessage(Msg.detail("at ${loc.world.name} ${loc.blockX} ${loc.blockY} ${loc.blockZ}"))
        val points = npcs.values.map { n ->
            NpcPoint(n.id, n.world, n.x, n.y, n.z, n.placed, n.placed && Bukkit.getWorld(n.world) != null, built[n.id] != null)
        }
        val findings = diagnoseNpcs(loc.world.name, loc.x, loc.y, loc.z, VIEW_DISTANCE, points,
            hasView = view != null && view.task?.isCancelled != true,
            waiting = view != null && (now < view.waitUntil || view.reset || view.resend),
            shown = { id ->
                val s = view?.shown?.get(id)
                when { s == null -> NpcShown.NO; s === built[id] -> NpcShown.YES; else -> NpcShown.OLD_COPY }
            },
            chunkSent = { id -> built[id]?.let { player.isChunkSent(it.chunkKey) } == true })
        val radius = (VIEW_DISTANCE + 16).toInt()
        fun blocks(d: Double) = "%.1f".format(d)
        fun moveHere(id: String) = Component.text("/npc movehere $id", NamedTextColor.YELLOW)
            .clickEvent(ClickEvent.suggestCommand("/npc movehere $id"))
        findings.forEach { f ->
            sender.sendMessage(when (f) {
                is NpcFinding.Near -> Msg.detailText("admin.npcs.debug-near", "npc" to f.id, "distance" to blocks(f.distance),
                    "state" to Texts.parse(when (f.state) {
                        NpcNearState.SHOWN -> "admin.npcs.debug-state-shown"
                        NpcNearState.OLD_COPY -> "admin.npcs.debug-state-old-copy"
                        NpcNearState.NO_VIEW -> "admin.npcs.debug-state-no-view"
                        NpcNearState.TOO_FAR -> "admin.npcs.debug-state-too-far"
                        NpcNearState.CHUNK_NOT_SENT -> "admin.npcs.debug-state-chunk"
                        NpcNearState.WAITING -> "admin.npcs.debug-state-waiting"
                        NpcNearState.PENDING -> "admin.npcs.debug-state-pending"
                    }, "view" to VIEW_DISTANCE.toInt()))
                is NpcFinding.NotBuilt -> Msg.detailText("admin.npcs.debug-not-built", "npc" to f.id, "distance" to blocks(f.distance))
                is NpcFinding.OtherWorld -> Msg.detailText("admin.npcs.debug-other-world", "npc" to f.id, "world" to f.world,
                    "here" to loc.world.name, "command" to moveHere(f.id))
                is NpcFinding.WorldMissing -> Msg.detailText("admin.npcs.debug-world-missing", "npc" to f.id, "world" to f.world)
                is NpcFinding.Nearest -> Msg.detailText("admin.npcs.debug-nearest", "radius" to radius, "npc" to f.id, "distance" to blocks(f.distance))
                NpcFinding.NoneInWorld -> Msg.detailText("admin.npcs.debug-none-in-world", "radius" to radius)
            })
        }
        return 1
    }

    private fun listSkins(sender: CommandSender): Int {
        val files = skins.files()
        sender.sendMessage(Msg.text("admin.npcs.skins-title", "count" to files.size, tone = Msg.Tone.INFO))
        if (files.isEmpty()) sender.sendMessage(Msg.detailText("admin.npcs.skins-none", "command" to "/npc set <id> skin <file>.png"))
        files.forEach { f ->
            val users = npcs.values.filter { it.skin.equals(f, true) || it.skin.equals("file:$f", true) }
            sender.sendMessage(if (users.isEmpty()) Msg.detailText("admin.npcs.skin-unused", "file" to f)
                else Msg.detail("$f: " + users.joinToString(", ") { "${it.id} (${skins.status(it.skin!!, it.slim)})" }))
        }
        npcs.values.filter { n -> n.skin?.let { skins.isImage(it) && it.removePrefix("file:") !in files && !it.startsWith("http", true) } == true }
            .forEach { sender.sendMessage(Msg.detailText("admin.npcs.skin-missing", "npc" to it.id, "file" to it.skin)) }
        return 1
    }

    companion object {
        const val TAG = "femmobs.npc"
        private const val TEAM = "femmobs_npc"
        /** Players this close get the NPC sent to them (FancyNpcs' default). */
        val VIEW_DISTANCE: Double get() = Tuning.current.npcViewDistance
        /** NPCs are first sent this long after joining, and their player list entries go this long after (as in FancyNpcs). */
        private const val JOIN_DELAY_MS = 2_000L
        private const val ENTRY_MS = 2_000L
        private val VIEW_DISTANCE_SQ: Double get() = VIEW_DISTANCE * VIEW_DISTANCE
        private val ID = Regex("[A-Za-z0-9_-]{1,32}")
        private val OPTIONS = linkedMapOf(
            "name" to "", "skin" to "", "slim" to "", "type" to "", "show-name" to "", "description" to "",
            "look-at-players" to "", "look-distance" to "", "glowing" to "", "glow-color" to "", "scale" to "",
            "pose" to "", "collidable" to "", "dialog" to "", "quest" to "", "server" to "", "cooldown" to "", "permission" to "",
            "protect" to "",
        )

        internal fun formatTextureSkin(value: String?, signature: String?): String? {
            val clean = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val sig = signature?.trim()?.takeIf { it.isNotEmpty() }
            return if (sig == null) "texture:$clean" else "texture:$clean:$sig"
        }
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

    /** Questlines (lowercase) where [player] has a quest ready to turn in; empty if FemQuests is older or missing. */
    @Suppress("UNCHECKED_CAST")
    fun ready(player: Player): Set<String> =
        (call("femMobsReadyQuestlines", player) as? Collection<String>)?.mapTo(HashSet()) { it.lowercase() } ?: emptySet()

    @Suppress("UNCHECKED_CAST")
    fun questlines(): List<String> = (call("femMobsQuestlines") as? Collection<String>)?.toList() ?: emptyList()
}
