package dev.femmobs

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.command.brigadier.argument.ArgumentTypes
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import net.kyori.adventure.title.Title
import org.bukkit.Bukkit
import org.bukkit.Difficulty
import org.bukkit.GameMode
import org.bukkit.GameRule
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.block.Chest
import org.bukkit.command.CommandSender
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mob
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.generator.ChunkGenerator
import org.bukkit.generator.WorldInfo
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.logging.Level
import kotlin.random.Random

// ---------------------------------------------------------------- settings

enum class InstanceKind { ARENA, DUNGEON, MAZE }

/** One chest loot line. [minTier]: only in runs at that difficulty (its place in `difficulties:`) or harder. */
class LootLine(val material: Material, val min: Int, val max: Int, val chance: Int, val minTier: Int = 0)

/** A difficulty a run can be played at: everything is multiplied by these. [tier] is its place in the list. */
class InstanceDifficulty(
    val key: String,
    val tier: Int,
    val label: String,
    val mobs: Double,
    val health: Double,
    val damage: Double,
    val loot: Double,
    val rewards: Double,
)

class InstanceRewards(
    val commandsEnabled: Boolean,
    val everyone: List<String>,
    val top: List<String>,
    val chestsEnabled: Boolean,
    /** true: chests are there from the start; false: they appear when the run is cleared. */
    val chestsAtStart: Boolean,
    val chestRolls: Int,
    val loot: List<LootLine>,
    /** The boss at the end, or null for none. */
    val boss: MobProfile?,
    /** This type's boss only: more health (as less damage taken) and more damage dealt, on top of the difficulty. */
    val bossHealth: Double = 1.0,
    val bossDamage: Double = 1.0,
    /** Mobs that come in with the boss (`boss.with`), scaled like the waves; replaces a scheduled arena's battle escort. */
    val bossWith: List<Pair<StructureMob, Int>> = emptyList(),
)

class InstanceType(
    val key: String,
    val kind: InstanceKind,
    val name: String,
    val enabled: Boolean,
    val cooldownMinutes: Long,
    val timeLimitSeconds: Long,
    val keepItems: Boolean,
    val lives: Int,
    val size: ConfigurationSection,
    val palette: InstancePalette,
    /** Arena waves (each a mob -> amount map); every wave at once when [wavesEnabled] is false. */
    val waves: List<Map<StructureMob, Int>>,
    val wavesEnabled: Boolean,
    val waveDelaySeconds: Int,
    /** Dungeon and maze mobs, by chance. */
    val roster: List<StructureMob>,
    val perRoom: Int,
    val total: Int,
    val extraPerPlayer: Int,
    val progressive: Boolean,
    val maxAlive: Int,
    /** Chance (percent) of a chest in a dungeon room / at a maze dead end. */
    val chestChance: Int,
    val rewards: InstanceRewards,
    /** Dungeon decorations (along the walls, hanging from the ceiling). */
    val decor: DungeonDecor,
    /** Difficulty keys this type can be played at; the first is used when nobody picks. */
    val difficulties: List<String>,
    /**
     * Types this one rolls between (`pool:`): a run of it is a run of one of these, picked at random when it
     * starts (its blocks, waves, boss and rewards); the cooldown, key and difficulties are this type's.
     */
    val pool: List<String> = emptyList(),
) {
    fun pick(random: java.util.Random): StructureMob {
        var roll = random.nextInt(roster.sumOf { it.weight })
        for (mob in roster) { roll -= mob.weight; if (roll < 0) return mob }
        return roster.last()
    }
}

/**
 * Texts from messages.yml (`instances:`, `instances.types.<type>` for one type's own), switched on and off by
 * `notifications:` in instances.yml (and `types.<type>.notifications`). A switched-off text reads as "".
 */
class InstanceMessages(
    private val texts: Map<String, String>,
    private val typeTexts: Map<String, Map<String, String>>,
    private val switches: Map<String, Boolean>,
    private val typeSwitches: Map<String, Map<String, Boolean>>,
) {
    operator fun get(key: String): String = get(key, null)
    fun get(key: String, type: InstanceType?): String {
        val switch = SWITCH_OF[key]
        if (switch != null && (type?.let { typeSwitches[it.key]?.get(switch) } ?: switches[switch] ?: true) == false) return ""
        return type?.let { typeTexts[it.key]?.get(key) } ?: texts[key] ?: ""
    }

    companion object {
        /** Message key -> the notifications switch that turns it off. */
        val SWITCH_OF = mapOf(
            "enter-title" to "enter-title", "enter-subtitle" to "enter-title", "enter-chat" to "enter-chat",
            "wave-start" to "waves", "wave-cleared" to "waves", "boss" to "boss", "boss-defeated" to "boss",
            "clear-title" to "clear-title", "clear-subtitle" to "clear-title", "clear-chat" to "clear-chat",
            "rewards" to "rewards", "clear-broadcast" to "clear-broadcast", "fail-broadcast" to "fail-broadcast",
            "key-dropped" to "key-drop", "lobby-bar" to "lobby-bar",
        )
    }
}

/** A boss that can drop a key: of [type] at [difficulty], [chance] percent. */
class KeyDrop(val type: String, val difficulty: String, val chance: Int)

class InstanceSettings(
    val enabled: Boolean,
    val maxRunning: Int,
    val nearbyRadius: Double,
    val joinWindowSeconds: Int,
    val maxPlayers: Int,
    val announceRadius: Double,
    /** Make and delete instance worlds through Multiverse-Core when it's installed. */
    val useMultiverse: Boolean,
    val returnDelaySeconds: Int,
    val keyMaterial: Material,
    val keyName: String,
    val keyLore: List<String>,
    /**
     * FemItems item id for a key, with <type> and <difficulty> in it (e.g. `femmobs:<type>_key_<difficulty>`), or
     * null. When FemItems has that item, keys are given as it (its texture, drops and /femitems give work too).
     */
    val keyFemItems: String?,
    /** Boss profile key -> what key it drops and how often. */
    val keyDrops: Map<String, KeyDrop>,
    val types: Map<String, InstanceType>,
    val messages: InstanceMessages,
    val difficulties: Map<String, InstanceDifficulty>,
)

/** [messages]/[bundledMessages]: the server's messages.yml and the jar's, for the `instances:` texts. */
fun loadInstanceSettings(yaml: ConfigurationSection, bundled: ConfigurationSection, messages: ConfigurationSection,
                         bundledMessages: ConfigurationSection, profiles: Map<String, MobProfile>): InstanceSettings {
    fun material(id: String?, at: String): Material {
        val text = id?.lowercase()?.removePrefix("minecraft:") ?: throw IllegalArgumentException("$at is missing")
        return Material.matchMaterial(text) ?: throw IllegalArgumentException("Unknown block/item '$id' at $at")
    }
    fun palette(section: ConfigurationSection?, key: String, at: String): Palette {
        val entry = section?.get(key)
        return when (entry) {
            is ConfigurationSection -> Palette(entry.getKeys(false).map { material(it, "$at.$key") to entry.getInt(it).coerceAtLeast(1) })
            is String -> Palette(listOf(material(entry, "$at.$key") to 1))
            else -> throw IllegalArgumentException("$at.$key is missing")
        }
    }
    fun mob(key: String, weight: Int, at: String): StructureMob {
        val profile = profiles[key] ?: profiles.values.firstOrNull { it.key.equals(key, true) }
        val type = if (profile != null) null else runCatching { EntityType.valueOf(key.uppercase()) }.getOrNull()
            ?.takeIf { it.isSpawnable && it.entityClass?.let { c -> Mob::class.java.isAssignableFrom(c) } == true }
            ?: throw IllegalArgumentException("$at.$key is neither a mob profile in mobs/ nor a vanilla mob type")
        return StructureMob(key, profile, type, weight)
    }
    fun mobMap(section: ConfigurationSection?, at: String): List<Pair<StructureMob, Int>> =
        section?.getKeys(false)?.map { key ->
            val amount = section.getInt(key)
            require(amount > 0) { "$at.$key must be above 0" }
            mob(key, amount, at) to amount
        } ?: emptyList()

    val difficulties = LinkedHashMap<String, InstanceDifficulty>()
    (yaml.getConfigurationSection("difficulties") ?: bundled.getConfigurationSection("difficulties"))?.let { section ->
        section.getKeys(false).forEachIndexed { tier, raw ->
            val d = section.getConfigurationSection(raw) ?: throw IllegalArgumentException("difficulties.$raw must be a section")
            fun mult(key: String) = d.getDouble(key, 1.0).coerceIn(0.1, 20.0)
            difficulties[raw.lowercase()] = InstanceDifficulty(raw.lowercase(), tier, d.getString("label", raw)!!,
                mult("mobs"), mult("health"), mult("damage"), mult("loot"), mult("rewards"))
        }
    }
    require(difficulties.isNotEmpty()) { "difficulties needs at least one difficulty" }
    val types = LinkedHashMap<String, InstanceType>()
    yaml.getConfigurationSection("types")?.getKeys(false)?.forEach { raw ->
        val key = raw.lowercase()
        val at = "types.$raw"
        val t = yaml.getConfigurationSection(at)!!
        val kind = runCatching { InstanceKind.valueOf(t.getString("kind", key)!!.uppercase()) }.getOrNull()
            ?: throw IllegalArgumentException("$at.kind must be arena, dungeon or maze")
        val blocks = t.getConfigurationSection("blocks")
        val pal = InstancePalette(
            floor = palette(blocks, "floor", "$at.blocks"),
            wall = palette(blocks, "wall", "$at.blocks"),
            ceiling = if (blocks?.contains("ceiling") == true) palette(blocks, "ceiling", "$at.blocks") else palette(blocks, "wall", "$at.blocks"),
            accent = material(blocks?.getString("accent", "minecraft:gold_block"), "$at.blocks.accent"),
            light = material(blocks?.getString("light", "minecraft:glowstone"), "$at.blocks.light"),
            pillar = if (blocks?.contains("pillar") == true) palette(blocks, "pillar", "$at.blocks") else palette(blocks, "wall", "$at.blocks"),
            trim = blocks?.getString("trim")?.takeIf { it.isNotBlank() }?.let { material(it, "$at.blocks.trim") },
        )
        // Decorations are block data strings (they can have states, e.g. lit candles); checked here so a typo
        // fails the reload instead of a run.
        fun blockData(text: String, where: String): String {
            val data = if (':' in text.substringBefore('[')) text else "minecraft:$text"
            runCatching { Bukkit.createBlockData(data) }.getOrElse { throw IllegalArgumentException("$where: '$text' isn't a block (${it.message})") }
            return data
        }
        val decorSection = t.getConfigurationSection("decor")
        val decor = DungeonDecor(
            decor = decorSection?.getConfigurationSection("floor")?.let { f -> f.getKeys(false).map { blockData(it, "$at.decor.floor") to f.getInt(it).coerceAtLeast(1) } } ?: emptyList(),
            decorChance = decorSection?.getInt("floor-chance", 12)?.coerceIn(0, 100) ?: 0,
            hanging = decorSection?.getString("hanging")?.takeIf { it.isNotBlank() }?.let { blockData(it, "$at.decor.hanging") },
            hangingChance = decorSection?.getInt("hanging-chance", 6)?.coerceIn(0, 100) ?: 0,
            chain = blockData(decorSection?.getString("chain")?.takeIf { it.isNotBlank() } ?: "minecraft:iron_chain[axis=y]", "$at.decor.chain"),
            // Placed against a wall face, so it must take a north/south/east/west face (vine, glow_lichen, ...).
            wall = decorSection?.getConfigurationSection("wall")?.let { w ->
                w.getKeys(false).map { key ->
                    val data = blockData(key, "$at.decor.wall")
                    blockData(DungeonDecor.onFace(data, "north"), "$at.decor.wall (it needs faces, like vine or glow_lichen)")
                    data to w.getInt(key).coerceAtLeast(1)
                }
            } ?: emptyList(),
            wallChance = decorSection?.getInt("wall-chance", 10)?.coerceIn(0, 100) ?: 0,
        )
        val waves = ArrayList<Map<StructureMob, Int>>()
        if (kind == InstanceKind.ARENA) {
            t.getMapList("waves.list").forEachIndexed { i, wave ->
                val map = LinkedHashMap<StructureMob, Int>()
                wave.forEach { (k, v) ->
                    val amount = v.toString().toIntOrNull() ?: throw IllegalArgumentException("$at.waves.list[$i].$k must be a number")
                    require(amount > 0) { "$at.waves.list[$i].$k must be above 0" }
                    map[mob(k.toString(), amount, "$at.waves.list[$i]")] = amount
                }
                if (map.isNotEmpty()) waves += map
            }
            require(waves.isNotEmpty() || t.getStringList("pool").isNotEmpty()) { "$at.waves.list needs at least one wave" }
        }
        val roster = mobMap(t.getConfigurationSection("mobs.roster"), "$at.mobs.roster").map { it.first }
        if (kind != InstanceKind.ARENA) require(roster.isNotEmpty()) { "$at.mobs.roster needs at least one mob" }
        val r = t.getConfigurationSection("rewards")
        val loot = r?.getMapList("chests.loot")?.mapIndexed { i, line ->
            val lineAt = "$at.rewards.chests.loot[$i]"
            val item = material(line["item"]?.toString(), "$lineAt.item")
            val amount = line["amount"]?.toString() ?: "1"
            val min = amount.substringBefore('-').trim().toIntOrNull() ?: throw IllegalArgumentException("$lineAt.amount must be like 2 or 1-3")
            val max = amount.substringAfter('-', amount).trim().toIntOrNull() ?: min
            val minTier = line["min-difficulty"]?.toString()?.lowercase()?.let { key ->
                difficulties[key]?.tier ?: throw IllegalArgumentException("$lineAt.min-difficulty '$key' is not one of ${difficulties.keys.joinToString(", ")}")
            } ?: 0
            LootLine(item, min.coerceAtLeast(1), max.coerceAtLeast(min.coerceAtLeast(1)), line["chance"]?.toString()?.toIntOrNull()?.coerceIn(0, 100) ?: 100, minTier)
        } ?: emptyList()
        val bossKey = r?.getString("boss.mob", "")?.takeIf { r.getBoolean("boss.enabled", true) && it.isNotBlank() }
        val boss = bossKey?.let { profiles[it] ?: profiles.values.firstOrNull { p -> p.key.equals(it, true) }
            ?: throw IllegalArgumentException("$at.rewards.boss.mob '$it' is not a mob profile in mobs/") }
        // A rolling type (pool:) may leave rewards out: the type it rolls brings its own.
        val appear = (r?.getString("chests.appear") ?: if (kind == InstanceKind.ARENA) "clear" else "start").lowercase()
        require(appear == "start" || appear == "clear") { "$at.rewards.chests.appear must be start or clear" }
        val allowed = t.getStringList("difficulties").map { it.lowercase() }.ifEmpty { difficulties.keys.toList() }
        allowed.forEach { require(it in difficulties) { "$at.difficulties: '$it' is not one of ${difficulties.keys.joinToString(", ")}" } }
        types[key] = InstanceType(
            key = key,
            kind = kind,
            name = t.getString("name", key)!!,
            enabled = t.getBoolean("enabled", true),
            cooldownMinutes = if (t.getBoolean("cooldown.enabled", true)) t.getLong("cooldown.minutes", 30).coerceIn(0, 10_080) else 0,
            timeLimitSeconds = t.getLong("time-limit-minutes", 15).coerceIn(0, 600) * 60,
            keepItems = t.getBoolean("death.keep-items", true),
            lives = t.getInt("death.lives", 0).coerceIn(0, 20),
            size = t.getConfigurationSection("size") ?: YamlConfiguration(),
            palette = pal,
            waves = waves,
            wavesEnabled = t.getBoolean("waves.enabled", true),
            waveDelaySeconds = t.getInt("waves.delay-seconds", 8).coerceIn(0, 120),
            roster = roster,
            perRoom = t.getInt("mobs.per-room", 4).coerceIn(0, 40),
            total = t.getInt("mobs.total", 20).coerceIn(0, 300),
            extraPerPlayer = t.getInt("mobs.extra-per-player", 1).coerceIn(0, 40),
            progressive = t.getBoolean("mobs.progressive", true),
            maxAlive = t.getInt("mobs.max-alive", 8).coerceIn(1, 100),
            chestChance = (r?.getInt(if (kind == InstanceKind.MAZE) "chests.dead-end-chance" else "chests.room-chance", 50) ?: 50).coerceIn(0, 100),
            decor = decor,
            rewards = InstanceRewards(
                commandsEnabled = r?.getBoolean("commands.enabled", true) ?: false,
                everyone = r?.getStringList("commands.everyone")?.map { it.removePrefix("/") } ?: emptyList(),
                top = r?.getStringList("commands.top")?.map { it.removePrefix("/") } ?: emptyList(),
                chestsEnabled = r?.getBoolean("chests.enabled", true) ?: false,
                chestsAtStart = appear == "start",
                chestRolls = r?.getInt("chests.rolls", 3)?.coerceIn(1, 27) ?: 3,
                loot = loot,
                boss = boss,
                bossHealth = (r?.getDouble("boss.health", 1.0) ?: 1.0).coerceIn(0.1, 10.0),
                bossDamage = (r?.getDouble("boss.damage", 1.0) ?: 1.0).coerceIn(0.1, 10.0),
                bossWith = mobMap(r?.getConfigurationSection("boss.with"), "$at.rewards.boss.with"),
            ),
            difficulties = allowed,
            pool = t.getStringList("pool").map { it.lowercase() },
        )
    }
    types.values.forEach { type ->
        type.pool.forEach { require(it in types && it != type.key) { "types.${type.key}.pool: '$it' is not another instance type" } }
        type.pool.forEach { require(types[it]!!.pool.isEmpty()) { "types.${type.key}.pool: '$it' has a pool of its own (only one level of rolling)" } }
    }
    val keyDrops = LinkedHashMap<String, KeyDrop>()
    yaml.getConfigurationSection("key-drops")?.getKeys(false)?.forEach { profile ->
        val type = yaml.getString("key-drops.$profile.type")?.lowercase() ?: throw IllegalArgumentException("key-drops.$profile.type is missing")
        require(type in types) { "key-drops.$profile.type '$type' is not an instance type" }
        require(profile in profiles) { "key-drops.$profile is not a mob profile in mobs/" }
        val level = yaml.getString("key-drops.$profile.difficulty")?.lowercase() ?: types[type]!!.difficulties.first()
        require(level in types[type]!!.difficulties) { "key-drops.$profile.difficulty '$level' isn't one $type can be played at" }
        keyDrops[profile] = KeyDrop(type, level, yaml.getInt("key-drops.$profile.chance", 10).coerceIn(0, 100))
    }
    val texts = HashMap<String, String>()
    val typeTexts = HashMap<String, HashMap<String, String>>()
    for (source in listOf(bundledMessages, messages)) {
        val section = source.getConfigurationSection("instances") ?: continue
        section.getKeys(false).forEach { key -> if (key != "types") section.getString(key)?.let { texts[key] = it } }
        section.getConfigurationSection("types")?.let { types ->
            types.getKeys(false).forEach { type ->
                val own = typeTexts.getOrPut(type.lowercase()) { HashMap() }
                types.getConfigurationSection(type)?.let { t -> t.getKeys(false).forEach { key -> t.getString(key)?.let { own[key] = it } } }
            }
        }
    }
    fun switches(section: ConfigurationSection?): Map<String, Boolean> =
        section?.getKeys(false)?.associateWith { section.getBoolean(it) } ?: emptyMap()
    val switches = switches(bundled.getConfigurationSection("notifications")) + switches(yaml.getConfigurationSection("notifications"))
    val typeSwitches = types.keys.associateWith { switches(yaml.getConfigurationSection("types.$it.notifications")) }
    return InstanceSettings(
        enabled = yaml.getBoolean("enabled", true),
        maxRunning = yaml.getInt("max-running", 3).coerceIn(1, 20),
        nearbyRadius = yaml.getDouble("party.nearby-radius", 10.0).coerceIn(0.0, 200.0),
        joinWindowSeconds = yaml.getInt("party.join-window-seconds", 30).coerceIn(0, 600),
        maxPlayers = yaml.getInt("party.max-players", 6).coerceIn(1, 50),
        announceRadius = yaml.getDouble("party.announce-radius", 0.0).coerceIn(0.0, 10_000.0),
        useMultiverse = yaml.getBoolean("use-multiverse", true),
        returnDelaySeconds = yaml.getInt("return-delay-seconds", 30).coerceIn(0, 600),
        keyMaterial = material(yaml.getString("key.material", "minecraft:trial_key"), "key.material"),
        keyName = yaml.getString("key.name", "<type> Key")!!,
        keyLore = yaml.getStringList("key.lore"),
        keyFemItems = yaml.getString("key.femitems-id", "")?.takeIf { it.isNotBlank() }?.lowercase(),
        keyDrops = keyDrops,
        types = types,
        messages = InstanceMessages(texts, typeTexts, switches, typeSwitches),
        difficulties = difficulties,
    )
}

/** Empty chunks: the instance world is a void with only the generated structure in it. */
internal class VoidGenerator : ChunkGenerator() {
    override fun shouldGenerateNoise() = false
    override fun shouldGenerateSurface() = false
    override fun shouldGenerateCaves() = false
    override fun shouldGenerateDecorations() = false
    override fun shouldGenerateMobs() = false
    override fun shouldGenerateStructures() = false
    override fun getFixedSpawnLocation(world: World, random: java.util.Random) = Location(world, 0.5, InstanceFeature.FLOOR_Y.toDouble(), 0.5)
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getBaseHeight(worldInfo: WorldInfo, random: java.util.Random, x: Int, z: Int, heightMap: org.bukkit.HeightMap) = InstanceFeature.FLOOR_Y
}

// ---------------------------------------------------------------- runtime

/**
 * Generated arenas, dungeons and mazes, each in its own temporary void world. A key (or /instance start) opens a
 * lobby; when it starts, the world is made, the structure built, the party teleported in. Cleared or failed, the
 * party goes back to where they were and the world is deleted. Paper only (Folia can't create worlds at runtime);
 * everything here runs on the main thread (the global region scheduler and Paper events).
 */
class InstanceFeature(private val plugin: FemMobsPlugin, private val dataFolder: File) : Listener {
    private val mini = MiniMessage.miniMessage()
    private val keyTag = NamespacedKey(plugin, "instance_key")
    @Volatile private var settings: InstanceSettings? = null
    private val folia = runCatching { Class.forName("io.papermc.paper.threadedregions.RegionizedServer") }.isSuccess

    private class Member(val id: UUID, var name: String, val returnTo: Location, var livesLeft: Int) {
        var out = false
        var kills = 0
    }

    /** [leader] null: a scheduled boss arena, open to the whole server; only who clicked [Join] goes in. */
    private class Lobby(val id: Int, val type: InstanceType, val difficulty: InstanceDifficulty, val leader: UUID?, val startsAt: Long, val refund: ItemStack?,
                        val windowSeconds: Int) {
        val scheduled get() = leader == null
        val joined = LinkedHashSet<UUID>()
        var task: ScheduledTask? = null
        /** The countdown, shown to everyone who'll be teleported in (the leader, who joined, and who's near enough). */
        val bar: BossBar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.YELLOW, BossBar.Overlay.NOTCHED_10)
        val viewers = HashSet<UUID>()
        /** Its run is being built (over several ticks); it stays a lobby until the players go in. */
        var building = false
    }

    /** Players a lobby will take in if it started now: the leader, who joined, and who's close to the leader. */
    private fun goingIn(lobby: Lobby): List<Player> {
        val s = settings ?: return emptyList()
        if (lobby.leader == null) return lobby.joined.mapNotNull { Bukkit.getPlayer(it) }.filter { inside(it.uniqueId) == null && !it.isDead }.take(s.maxPlayers)
        val leader = Bukkit.getPlayer(lobby.leader) ?: return emptyList()
        val party = LinkedHashSet<Player>()
        party += leader
        lobby.joined.mapNotNull { Bukkit.getPlayer(it) }.forEach { party += it }
        if (s.nearbyRadius > 0) leader.world.players.filter { p ->
            p != leader && p.gameMode != GameMode.SPECTATOR && p.location.distance(leader.location) <= s.nearbyRadius
        }.sortedBy { it.location.distance(leader.location) }.forEach { party += it }
        return party.filter { inside(it.uniqueId) == null && !it.isDead }.take(s.maxPlayers)
    }

    /** Once a second: the countdown bars of open lobbies. */
    private fun updateLobbies(now: Long) {
        val s = settings ?: return
        for (lobby in lobbies.values.toList()) {
            val left = ((lobby.startsAt - now + 999) / 1000).coerceAtLeast(0)
            lobby.bar.name(mini.deserialize(text("lobby-bar", lobby.type), TagResolver.resolver(
                Placeholder.unparsed("type", lobby.type.name),
                Placeholder.parsed("difficulty", lobby.difficulty.label),
                Placeholder.unparsed("seconds", left.toString()),
            )))
            lobby.bar.progress((left.toFloat() / lobby.windowSeconds.coerceAtLeast(1)).coerceIn(0f, 1f))
            val going = if (text("lobby-bar", lobby.type).isEmpty()) emptySet() else goingIn(lobby).map { it.uniqueId }.toSet()
            (lobby.viewers - going).forEach { id -> Bukkit.getPlayer(id)?.hideBossBar(lobby.bar) }
            (going - lobby.viewers).forEach { id -> Bukkit.getPlayer(id)?.showBossBar(lobby.bar) }
            lobby.viewers.clear(); lobby.viewers += going
        }
    }

    private fun hideLobbyBar(lobby: Lobby) {
        lobby.viewers.forEach { id -> Bukkit.getPlayer(id)?.hideBossBar(lobby.bar) }
        lobby.viewers.clear()
    }

    private enum class State { RUNNING, CLEARED, FAILED, ENDED }

    /** A key was used for a type with several difficulties: waiting for the player to click one. */
    private class Choice(val id: Int, val type: InstanceType, val player: UUID, val refund: ItemStack, val expiresAt: Long)

    private inner class Run(val id: Int, val type: InstanceType, val difficulty: InstanceDifficulty, val world: World, val layout: InstanceLayout, val origin: Location,
                            /** Made through Multiverse-Core, so it's deleted through it too. */
                            val viaMultiverse: Boolean = false) {
        /** Whose cooldown this run starts: the rolling type when this one was rolled from a pool. */
        var cooldownType: InstanceType = type
        val members = LinkedHashMap<UUID, Member>()
        val mobs = HashSet<UUID>()
        var state = State.RUNNING
        /** A console dry run: no players, no cooldown. */
        var preview = false
        /** Opened by the event schedule: starts no cooldown (players' keys stay usable). */
        var scheduled = false
        /** On every mob of this run, for its fight report. Not femmobs_ (that's the event orphan cleanup's prefix). */
        val fightTag = "femmobs.fight.${world.name}"
        val startedAt = System.currentTimeMillis()
        var endsAt = if (type.timeLimitSeconds > 0) startedAt + type.timeLimitSeconds * 1000 else Long.MAX_VALUE
        val bar: BossBar = BossBar.bossBar(Component.text(type.name), 1f, BossBar.Color.PURPLE, BossBar.Overlay.PROGRESS)
        var wave = 0 // arena: waves started so far
        /** Arena: when the next wave comes; 0 while a wave is being fought. */
        var nextWaveAt = startedAt + 5_000
        var bossId: UUID? = null
        var bossSpawned = false
        var bossDead = false
        val activeRooms = HashSet<Int>()
        var spawned = 0
        var returnAt = 0L
        val random = java.util.Random()
        /** Mobs that left the arena (vexes through walls, summons past the wall) and were put back, for the log. */
        @Volatile var strays = 0

        fun active(): List<Pair<Member, Player>> = members.values.filter { !it.out }.mapNotNull { m ->
            Bukkit.getPlayer(m.id)?.takeIf { it.isOnline && it.world == world }?.let { m to it }
        }
        fun alive(): Int = mobs.count { Bukkit.getEntity(it)?.let { e -> e.isValid && !e.isDead } == true }
        fun at(pos: Pos): Location = origin.clone().add(pos.x + 0.5, pos.y.toDouble(), pos.z + 0.5)
        fun resolver(vararg extra: TagResolver): TagResolver = TagResolver.resolver(
            Placeholder.unparsed("type", type.name),
            Placeholder.unparsed("id", id.toString()),
            Placeholder.parsed("difficulty", difficulty.label),
            *extra,
        )
    }

    private val runs = ConcurrentHashMap<Int, Run>()
    private val lobbies = ConcurrentHashMap<Int, Lobby>()
    private val runOfMob = ConcurrentHashMap<UUID, Run>()
    /** Instance mob -> how much more health it has (as less damage taken, like event bosses: no 1024 cap). */
    private val healthOf = ConcurrentHashMap<UUID, Double>()
    private val choices = ConcurrentHashMap<Int, Choice>()
    /** Difficulty choices (internal ids, never typed). */
    private var nextChoice = 1
    /** Instance world names count up for the whole session, so a new world never reuses one still being deleted. */
    private var nextWorld = 1

    /** The lowest number no lobby or run is using: a run on its own is always #1. */
    private fun freeId(): Int = generateSequence(1) { it + 1 }.first { !runs.containsKey(it) && !lobbies.containsKey(it) && !builds.containsKey(it) }
    private var ticker: ScheduledTask? = null
    private var roomWatcher: ScheduledTask? = null
    /** Type key -> when its cooldown ends (epoch ms). */
    private val cooldowns = ConcurrentHashMap<String, Long>()
    private val cooldownFile = File(dataFolder, "instances-data.yml")

    val available: Boolean get() = !folia && settings?.enabled == true

    // ---------------------------------------------------------------- lifecycle

    /** Reads instances.yml (written from the jar the first time). Throws on a bad config; the old one stays. */
    fun load(profiles: Map<String, MobProfile>) {
        val file = File(dataFolder, "instances.yml")
        if (!file.exists()) plugin.saveResource("instances.yml", false)
        val bundled = YamlConfiguration()
        plugin.getResource("instances.yml")!!.bufferedReader().use { bundled.load(it) }
        settings = loadInstanceSettings(YamlConfiguration.loadConfiguration(file), bundled, Texts.server, Texts.bundled, profiles)
    }

    fun start() {
        val data = YamlConfiguration.loadConfiguration(cooldownFile)
        data.getConfigurationSection("cooldowns")?.let { s -> s.getKeys(false).forEach { cooldowns[it] = s.getLong(it) } }
        cleanupLeftovers(data)
        if (folia) return
        ticker = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { tick() }, 20L, 20L)
        roomWatcher = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, {
            runCatching { watchRooms() }.onFailure { plugin.logger.log(Level.WARNING, "Instance room check failed", it) }
        }, 4L, 4L)
    }

    /** Ends every run right away (plugin stopping): players go back, worlds are deleted. */
    fun shutdown() {
        ticker?.cancel()
        roomWatcher?.cancel()
        lobbies.values.toList().forEach { cancelLobby(it, refund = true) }
        // Runs still being built: stop building and delete their worlds.
        builds.values.toList().forEach { job -> job.task?.cancel(); job.world?.let { removeWorld(it, job.viaMultiverse, async = false) } }
        builds.clear()
        choices.values.toList().forEach { c -> choices.remove(c.id); Bukkit.getPlayer(c.player)?.let { give(it, c.refund) } }
        runs.values.toList().forEach { run ->
            run.state = State.ENDED
            run.members.values.forEach { m -> Bukkit.getPlayer(m.id)?.let { p -> if (p.world == run.world) p.teleport(m.returnTo) } }
            close(run, async = false)
        }
        saveData()
    }

    /** Worlds or returns left by a crash or a reload: send players home and delete the old worlds. */
    private fun cleanupLeftovers(data: YamlConfiguration) {
        Bukkit.getWorlds().filter { it.name.startsWith(WORLD_PREFIX) }.forEach { world ->
            world.players.forEach { p -> pendingReturn(p.uniqueId)?.let { p.teleport(it) } ?: p.teleport(plugin.mainWorld().spawnLocation) }
        }
        // Worlds Multiverse still knows (loaded or not) go through it, so its worlds.yml forgets them too.
        if (MultiverseWorlds.available()) runCatching {
            MultiverseWorlds.worldsStartingWith(WORLD_PREFIX).forEach { name ->
                if (MultiverseWorlds.delete(name, plugin.logger)) plugin.logger.info("Instances: deleted leftover world $name (Multiverse).")
            }
        }.onFailure { plugin.logger.log(Level.WARNING, "Couldn't clean up leftover instance worlds through Multiverse", it) }
        Bukkit.getWorlds().filter { it.name.startsWith(WORLD_PREFIX) }.forEach { world ->
            val folder = world.worldFolder
            if (Bukkit.unloadWorld(world, false)) deleteFolder(folder)
        }
        Bukkit.getWorldContainer().listFiles { f -> f.isDirectory && f.name.startsWith(WORLD_PREFIX) }?.forEach { deleteFolder(it) }
        if (data.contains("returns")) plugin.logger.info("Instances: ${data.getConfigurationSection("returns")!!.getKeys(false).size} player(s) will be sent back when they join.")
    }

    // ---------------------------------------------------------------- data file (cooldowns, pending returns)

    private fun dataYaml(): YamlConfiguration = YamlConfiguration.loadConfiguration(cooldownFile)

    private fun saveData(edit: (YamlConfiguration) -> Unit = {}) {
        val yaml = dataYaml()
        yaml.set("cooldowns", null)
        cooldowns.forEach { (k, v) -> if (v > System.currentTimeMillis()) yaml.set("cooldowns.$k", v) }
        edit(yaml)
        runCatching { yaml.save(cooldownFile) }.onFailure { plugin.logger.log(Level.WARNING, "Couldn't save ${cooldownFile.name}", it) }
    }

    private fun setPendingReturn(id: UUID, location: Location?) = saveData { it.set("returns.$id", location) }
    private fun pendingReturn(id: UUID): Location? = dataYaml().getLocation("returns.$id")

    // ---------------------------------------------------------------- keys

    private val levelTag = NamespacedKey(plugin, "instance_difficulty")
    private val femItemsTag = NamespacedKey("femitems", "item")

    /** FemMobs' own key (when FemItems has no key item for it): the item from `key:`, tagged with type and difficulty. */
    fun keyItem(type: InstanceType, level: InstanceDifficulty?, amount: Int = 1): ItemStack {
        val s = settings!!
        val item = ItemStack(s.keyMaterial, amount.coerceIn(1, 64))
        item.editMeta { meta ->
            val resolver = TagResolver.resolver(Placeholder.unparsed("type", type.name), Placeholder.parsed("difficulty", level?.label ?: ""))
            meta.itemName(mini.deserialize(s.keyName, resolver))
            meta.lore(s.keyLore.map { mini.deserialize("<!italic>$it", resolver) })
            meta.setEnchantmentGlintOverride(true)
            meta.persistentDataContainer.set(keyTag, PersistentDataType.STRING, type.key)
            level?.let { meta.persistentDataContainer.set(levelTag, PersistentDataType.STRING, it.key) }
        }
        return item
    }

    private fun femItemsId(type: InstanceType, level: InstanceDifficulty): String? =
        settings?.keyFemItems?.replace("<type>", type.key)?.replace("<difficulty>", level.key)

    /**
     * Gives [player] [amount] keys: the FemItems item when FemItems has it (through `/femitems give`, so it gets
     * FemItems' texture), otherwise FemMobs' own. Runs the command on the global region; the key arrives on the
     * player's own thread.
     */
    fun giveKey(player: Player, type: InstanceType, level: InstanceDifficulty, amount: Int) {
        val id = femItemsId(type, level)
        if (id != null && Bukkit.getPluginManager().isPluginEnabled("FemItems")) {
            val feedback = mutableListOf<String>()
            val sender = Bukkit.createCommandSender { feedback += net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(it) }
            Bukkit.getGlobalRegionScheduler().execute(plugin) {
                Bukkit.dispatchCommand(sender, "femitems give ${player.name} $id $amount")
                // FemItems replies on the player's thread; an unknown item replies right away.
                if (feedback.any { it.contains("nknown") }) {
                    plugin.logger.warning("FemItems has no item '$id'; gave FemMobs' own ${type.name} key instead.")
                    player.scheduler.run(plugin, { give(player, keyItem(type, level, amount)) }, null)
                }
            }
            return
        }
        player.scheduler.run(plugin, { give(player, keyItem(type, level, amount)) }, null)
    }

    /** The type and difficulty (null: not set, pick one) of a key, FemMobs' own or a FemItems key item. */
    private fun keyOf(item: ItemStack?): Pair<InstanceType, InstanceDifficulty?>? {
        val s = settings ?: return null
        if (item == null || item.isEmpty || !item.hasItemMeta()) return null
        val data = item.itemMeta.persistentDataContainer
        data.get(keyTag, PersistentDataType.STRING)?.let { typeKey ->
            val type = s.types[typeKey] ?: return null
            return type to data.get(levelTag, PersistentDataType.STRING)?.let { s.difficulties[it] }
        }
        val id = data.get(femItemsTag, PersistentDataType.STRING) ?: return null
        if (s.keyFemItems == null) return null
        for (type in s.types.values) for (levelKey in type.difficulties) {
            val level = s.difficulties[levelKey] ?: continue
            if (femItemsId(type, level) == id) return type to level
        }
        return null
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onUseKey(event: PlayerInteractEvent) {
        if (event.hand != EquipmentSlot.HAND) return
        if (event.action != Action.RIGHT_CLICK_AIR && event.action != Action.RIGHT_CLICK_BLOCK) return
        val item = event.item ?: return
        // Old keys of a type that was removed still say so instead of doing nothing.
        val oldType = item.takeIf { it.hasItemMeta() }?.itemMeta?.persistentDataContainer?.get(keyTag, PersistentDataType.STRING)
        val (type, fixed) = keyOf(item) ?: run {
            if (oldType != null) { event.isCancelled = true; say(event.player, "unknown-type", Placeholder.unparsed("type", oldType)) }
            return
        }
        event.isCancelled = true
        val player = event.player
        val s = settings
        if (!available || s == null) { say(player, "unavailable"); return }
        if (!type.enabled) { say(player, "unknown-type", Placeholder.unparsed("type", type.name)); return }
        if (problem(player, type)) return
        val refund = item.clone().also { it.amount = 1 }
        item.amount -= 1
        // A key with its difficulty on it goes straight in; one without lets the player pick.
        val levels = type.difficulties.mapNotNull { s.difficulties[it] }
        if (fixed != null) { openLobby(player, type, fixed, refund); return }
        if (levels.size <= 1) { openLobby(player, type, levels.firstOrNull() ?: s.difficulties.values.first(), refund); return }
        // Several difficulties: Bedrock gets a Cumulus SimpleForm; Java gets clickable chat buttons.
        val choice = Choice(nextChoice++, type, player.uniqueId, refund, System.currentTimeMillis() + 60_000)
        choices[choice.id] = choice
        if (Bedrock.isBedrock(player) && BedrockForms.usable()) {
            val prompt = BedrockForms.text(mini.deserialize(text("choose-difficulty", type), Placeholder.unparsed("type", type.name)))
            val buttons = levels.map { level ->
                val label = BedrockForms.text(mini.deserialize(level.label))
                val detail = "x${level.mobs} mobs · x${level.health} HP · x${level.rewards} rewards"
                BedrockForms.Button(label, detail) {
                    Bukkit.getGlobalRegionScheduler().execute(plugin) {
                        choose(player, choice.id, level.key)
                    }
                }
            }
            val sent = BedrockForms.simple(
                player = player,
                title = type.name,
                content = prompt,
                buttons = buttons,
                closed = {
                    Bukkit.getGlobalRegionScheduler().execute(plugin) {
                        cancelChoice(player, choice.id)
                    }
                },
            )
            if (sent) return
        }
        var line = mini.deserialize(Msg.prefix + text("choose-difficulty", type), Placeholder.unparsed("type", type.name))
        levels.forEach { level ->
            line = line.append(Component.space()).append(
                mini.deserialize(text("difficulty-button", type), Placeholder.parsed("difficulty", level.label))
                    .clickEvent(ClickEvent.runCommand("/instance difficulty ${choice.id} ${level.key}")))
        }
        player.sendMessage(line)
    }

    private fun cancelChoice(player: Player, id: Int) {
        val choice = choices.remove(id)?.takeIf { it.player == player.uniqueId } ?: return
        if (player.isOnline) {
            player.scheduler.run(plugin, { give(player, choice.refund) }, null)
            say(player, "choice-expired", choice.type, Placeholder.unparsed("type", choice.type.name))
        }
    }

    private fun choose(player: Player, id: Int, levelKey: String) {
        val s = settings ?: return
        val choice = choices[id]?.takeIf { it.player == player.uniqueId } ?: run { say(player, "no-choice"); return }
        val level = s.difficulties[levelKey.lowercase()]?.takeIf { it.key in choice.type.difficulties } ?: run { say(player, "no-choice"); return }
        choices.remove(id)
        if (problem(player, choice.type)) { give(player, choice.refund); return }
        openLobby(player, choice.type, level, choice.refund)
    }

    private fun expireChoices(now: Long) {
        choices.values.filter { it.expiresAt < now }.forEach { choice ->
            choices.remove(choice.id)
            Bukkit.getPlayer(choice.player)?.let { give(it, choice.refund); say(it, "choice-expired", choice.type, Placeholder.unparsed("type", choice.type.name)) }
        }
    }

    /** Tells [player] why [type] can't start now; true if it can't. */
    private fun problem(player: Player, type: InstanceType, ignoreCooldown: Boolean = false): Boolean {
        val s = settings!!
        if (inside(player.uniqueId) != null || lobbyOf(player.uniqueId) != null || choices.values.any { it.player == player.uniqueId }) { say(player, "already-in"); return true }
        val until = cooldowns[type.key] ?: 0
        if (!ignoreCooldown && until > System.currentTimeMillis()) {
            say(player, "cooldown", type, Placeholder.unparsed("type", type.name), Placeholder.unparsed("time", duration((until - System.currentTimeMillis()) / 1000)))
            return true
        }
        if (runs.size + lobbies.size >= s.maxRunning) { say(player, "full"); return true }
        return false
    }

    // ---------------------------------------------------------------- lobby

    private fun lobbyOf(id: UUID): Lobby? = lobbies.values.firstOrNull { it.leader == id || id in it.joined }
    private fun inside(id: UUID): Run? = runs.values.firstOrNull { run -> run.members[id]?.out == false }

    private fun openLobby(leader: Player, type: InstanceType, difficulty: InstanceDifficulty, refund: ItemStack?) {
        val s = settings!!
        val lobby = Lobby(freeId(), type, difficulty, leader.uniqueId, System.currentTimeMillis() + s.joinWindowSeconds * 1000L, refund, s.joinWindowSeconds)
        lobbies[lobby.id] = lobby
        if (s.joinWindowSeconds <= 0) { launch(lobby); return }
        val resolver = TagResolver.resolver(
            Placeholder.unparsed("player", leader.name),
            Placeholder.unparsed("type", type.name),
            Placeholder.unparsed("seconds", s.joinWindowSeconds.toString()),
            Placeholder.unparsed("id", lobby.id.toString()),
            Placeholder.parsed("difficulty", difficulty.label),
        )
        val button = mini.deserialize(text("join-button", type), resolver)
            .clickEvent(ClickEvent.runCommand("/instance join ${lobby.id}"))
        val line = mini.deserialize(text("lobby-open", type), resolver).append(Component.space()).append(button)
        val bedrockLine = mini.deserialize(text("lobby-open", type), resolver).append(Component.space())
            .append(mini.deserialize(text("bedrock-join-hint", type), resolver))
        Bukkit.getOnlinePlayers().filter { p ->
            p != leader && (s.announceRadius <= 0 || (p.world == leader.world && p.location.distance(leader.location) <= s.announceRadius))
        }.forEach { p -> p.sendMessage(if (Bedrock.isBedrock(p)) bedrockLine else line) }
        // The leader is in already: they get a button to start right away (no waiting when alone).
        // Bedrock can't click chat, so they get a Start now / Wait form (and the command as a fallback line).
        val leaderLine = if (Bedrock.isBedrock(leader)) {
            mini.deserialize(Msg.prefix + text("lobby-leader", type), resolver).append(Component.space())
                .append(mini.deserialize(text("bedrock-start-hint", type), resolver))
        } else {
            mini.deserialize(Msg.prefix + text("lobby-leader", type), resolver).append(Component.space())
                .append(mini.deserialize(text("start-button", type), resolver).clickEvent(ClickEvent.runCommand("/instance go ${lobby.id}")))
        }
        leader.sendMessage(leaderLine)
        if (Bedrock.isBedrock(leader) && BedrockForms.usable()) {
            BedrockForms.modal(
                player = leader,
                title = BedrockForms.text(mini.deserialize(text("start-form-title", type), resolver)),
                content = BedrockForms.text(mini.deserialize(text("start-form-text", type), resolver)),
                yesLabel = BedrockForms.text(mini.deserialize(text("start-form-start", type), resolver)),
                noLabel = BedrockForms.text(mini.deserialize(text("start-form-wait", type), resolver)),
                onYes = { Bukkit.getGlobalRegionScheduler().execute(plugin) { if (lobbies[lobby.id] === lobby) startNow(leader, lobby.id) } },
            )
        }
        lobby.task = Bukkit.getGlobalRegionScheduler().runDelayed(plugin, { launch(lobby) }, s.joinWindowSeconds * 20L)
        updateLobbies(System.currentTimeMillis())
    }

    /** A scheduled boss arena is waiting for players or being fought. */
    fun scheduledRunning(): Boolean = lobbies.values.any { it.scheduled } || runs.values.any { it.scheduled && it.state == State.RUNNING }

    /** Type keys of the scheduled boss arenas waiting or running (for /event stop's suggestions). */
    fun scheduledKeys(): List<String> =
        (lobbies.values.filter { it.scheduled }.map { it.type.key } + runs.values.filter { it.scheduled && it.state == State.RUNNING }.map { it.cooldownType.key }).distinct()

    /** One line per scheduled boss arena, for /event list: what, at what difficulty, and how far along. */
    fun scheduledStatus(): List<String> {
        val now = System.currentTimeMillis()
        return lobbies.values.filter { it.scheduled }.map { l ->
            t("admin.instances.arena-waiting", "type" to l.type.name, "boss" to (l.type.rewards.boss?.name ?: t("admin.instances.boss-arena")),
                "joined" to l.joined.size, "seconds" to ((l.startsAt - now) / 1000).coerceAtLeast(0))
        } + runs.values.filter { it.scheduled && it.state == State.RUNNING }.map { r ->
            val left = if (r.endsAt == Long.MAX_VALUE) t("admin.instances.no-time-limit") else t("admin.instances.time-left", "time" to duration(((r.endsAt - now) / 1000).coerceAtLeast(0)))
            t("admin.instances.arena-fighting", "type" to r.type.name, "players" to r.active().size,
                "progress" to if (r.bossSpawned) t("admin.instances.boss-out") else t("admin.instances.wave", "wave" to r.wave), "mobs" to r.alive(), "left" to left)
        }
    }

    /**
     * /event stop: ends scheduled boss arenas like events. [typeKey] null = all of them, else that arena. Waiting
     * ones are cancelled, running ones fail (players go back). Returns the names of what was stopped.
     */
    fun stopScheduled(typeKey: String?): List<String> {
        val stopped = mutableListOf<String>()
        lobbies.values.filter { it.scheduled && (typeKey == null || it.type.key == typeKey) }.forEach { l ->
            cancelLobby(l, refund = false)
            l.joined.mapNotNull { Bukkit.getPlayer(it) }.forEach { say(it, "no-lobby") }
            stopped += l.type.name
        }
        runs.values.filter { it.scheduled && it.state == State.RUNNING && (typeKey == null || it.cooldownType.key == typeKey || it.type.key == typeKey) }.forEach { r ->
            fail(r, "fail-stopped"); stopped += r.type.name
        }
        return stopped
    }

    /**
     * The event schedule rolled a boss arena: [typeKey] opens for the whole server at [difficultyKey], with a [Join]
     * button for [joinSeconds]. It ignores and doesn't start the type's cooldown (keys stay usable). Returns why it
     * couldn't open, or null.
     */
    fun openScheduled(typeKey: String, difficultyKey: String, joinSeconds: Int): String? {
        val s = settings ?: return "instances.yml didn't load"
        if (!available) return if (folia) "instances don't work on Folia" else "instances are turned off"
        val type = s.types[typeKey] ?: return "instances.yml has no type '$typeKey'"
        if (!type.enabled) return "$typeKey is turned off"
        val difficulty = s.difficulties[difficultyKey] ?: return "instances.yml has no difficulty '$difficultyKey'"
        if (runs.size + lobbies.size >= s.maxRunning) return "max-running (${s.maxRunning}) runs are going on"
        val lobby = Lobby(freeId(), type, difficulty, null, System.currentTimeMillis() + joinSeconds * 1000L, null, joinSeconds)
        lobbies[lobby.id] = lobby
        val resolver = TagResolver.resolver(
            Placeholder.unparsed("type", type.name),
            Placeholder.unparsed("boss", type.rewards.boss?.name ?: type.name),
            Placeholder.unparsed("seconds", joinSeconds.toString()),
            Placeholder.unparsed("id", lobby.id.toString()),
            Placeholder.parsed("difficulty", difficulty.label),
        )
        val button = mini.deserialize(text("join-button", type), resolver).clickEvent(ClickEvent.runCommand("/instance join ${lobby.id}"))
        val line = mini.deserialize(text("scheduled-open", type), resolver).append(Component.space()).append(button)
        val bedrockLine = mini.deserialize(text("scheduled-open", type), resolver).append(Component.space())
            .append(mini.deserialize(text("bedrock-join-hint", type), resolver))
        Bukkit.getOnlinePlayers().forEach { p -> p.sendMessage(if (Bedrock.isBedrock(p)) bedrockLine else line) }
        Bukkit.getConsoleSender().sendMessage(line)
        lobby.task = Bukkit.getGlobalRegionScheduler().runDelayed(plugin, { launch(lobby) }, joinSeconds * 20L)
        return null
    }

    private fun join(player: Player, id: Int) {
        val s = settings ?: return
        val lobby = lobbies[id] ?: run { say(player, "no-lobby"); return }
        if (inside(player.uniqueId) != null || lobbyOf(player.uniqueId) != null) { say(player, "already-in"); return }
        if ((if (lobby.scheduled) 0 else 1) + lobby.joined.size >= s.maxPlayers) { say(player, "lobby-full"); return }
        lobby.joined += player.uniqueId
        say(player, "joined", lobby.type, Placeholder.unparsed("type", lobby.type.name),
            Placeholder.unparsed("seconds", ((lobby.startsAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0).toString()))
    }

    /** The leader's [Start now] button. */
    private fun startNow(player: Player, id: Int) {
        val lobby = lobbies[id]?.takeIf { it.leader == player.uniqueId } ?: run { say(player, "no-lobby"); return }
        lobby.task?.cancel()
        launch(lobby)
    }

    private fun cancelLobby(lobby: Lobby, refund: Boolean) {
        lobbies.remove(lobby.id)
        hideLobbyBar(lobby)
        lobby.task?.cancel()
        if (refund) lobby.refund?.let { key -> lobby.leader?.let { Bukkit.getPlayer(it) }?.let { give(it, key) } }
    }

    /**
     * Builds the run and brings the party in. On failure the key goes back to the leader. The lobby stays open while
     * the run is built (a few ticks), so cancelling it or the leader logging out still works the usual way.
     */
    private fun launch(lobby: Lobby) {
        if (lobby.building || lobbies[lobby.id] !== lobby) return
        val s = settings ?: return
        val leader = lobby.leader?.let { Bukkit.getPlayer(it) }
        // A leader who logs out cancels the lobby (and gets the key back) in onQuit, so they're online here.
        if (!lobby.scheduled && (leader == null || !leader.isOnline)) { cancelLobby(lobby, refund = false); return }
        if (lobby.scheduled && goingIn(lobby).isEmpty()) {
            cancelLobby(lobby, refund = false)
            nobodyCame(lobby)
            return
        }
        lobby.building = true
        lobby.task?.cancel()
        // A rolling type (pool:) picks the one it'll be now.
        val rolled = lobby.type.pool.mapNotNull { s.types[it]?.takeIf { t -> t.enabled } }.takeIf { it.isNotEmpty() }
            ?.let { it[ThreadLocalRandom.current().nextInt(it.size)] }
        build(lobby.id, rolled ?: lobby.type, lobby.difficulty) { result ->
            // Cancelled while it was being built (stopped, or the leader logged out): throw the world away.
            if (lobbies[lobby.id] !== lobby) { result.getOrNull()?.let { discard(it) }; return@build }
            lobbies.remove(lobby.id)
            hideLobbyBar(lobby)
            val members = goingIn(lobby)
            val run = result.getOrElse { failure ->
                plugin.logger.log(Level.SEVERE, "Couldn't build a ${lobby.type.name} instance", failure)
                val back = lobby.leader?.let { Bukkit.getPlayer(it) }
                if (back != null) {
                    lobby.refund?.let { give(back, it) }
                    say(back, "failed-to-build")
                } else members.forEach { say(it, "scheduled-failed") }
                return@build
            }
            run.cooldownType = lobby.type
            run.scheduled = lobby.scheduled
            if (members.isEmpty()) {
                // Everyone left while it was built.
                if (lobby.scheduled) nobodyCame(lobby) else lobby.refund?.let { key -> lobby.leader?.let { Bukkit.getPlayer(it) }?.let { give(it, key) } }
                discard(run)
                return@build
            }
            runs[run.id] = run
            beginReport(run)
            members.forEach { p -> enter(run, p) }
            if (rolled != null) members.forEach { p ->
                say(p, "arena-roll", lobby.type, Placeholder.unparsed("type", rolled.name), Placeholder.unparsed("pool", lobby.type.name),
                    Placeholder.unparsed("boss", rolled.rewards.boss?.name ?: rolled.name))
            }
            plugin.logger.info("Instance ${run.id} (${run.type.name}, ${run.difficulty.key}) started for ${members.joinToString(", ") { it.name }} in ${run.world.name}.")
        }
    }

    private fun nobodyCame(lobby: Lobby) {
        text("scheduled-nobody", lobby.type).takeIf { it.isNotEmpty() }?.let { nobody ->
            val line = mini.deserialize(nobody, TagResolver.resolver(
                Placeholder.unparsed("type", lobby.type.name), Placeholder.unparsed("boss", lobby.type.rewards.boss?.name ?: lobby.type.name)))
            Bukkit.getOnlinePlayers().forEach { it.sendMessage(line) }
        }
        plugin.logger.info("Scheduled boss arena ${lobby.type.key}: nobody joined, closed.")
    }

    private fun enter(run: Run, player: Player) {
        val member = Member(player.uniqueId, player.name, player.location.clone(), run.type.lives)
        run.members[player.uniqueId] = member
        setPendingReturn(player.uniqueId, member.returnTo)
        player.teleportAsync(run.at(run.layout.start)).thenAccept { moved ->
            if (!moved) { member.out = true; setPendingReturn(player.uniqueId, null); return@thenAccept }
            player.showBossBar(run.bar)
            val limit = if (run.type.timeLimitSeconds > 0) duration(run.type.timeLimitSeconds) else text("no-time-limit", run.type)
            player.showTitle(Title.title(mini.deserialize(text("enter-title", run.type), run.resolver()),
                mini.deserialize(text("enter-subtitle", run.type), run.resolver(Placeholder.parsed("time", limit)))))
            text("enter-chat", run.type).takeIf { it.isNotEmpty() }?.let { player.sendMessage(mini.deserialize(it, run.resolver(Placeholder.parsed("time", limit)))) }
        }
    }

    // ---------------------------------------------------------------- building

    /** A run being built: what [shutdown] must clean up if the plugin stops halfway. */
    private class BuildJob {
        @Volatile var world: World? = null
        var viaMultiverse = false
        var task: ScheduledTask? = null
    }
    private val builds = ConcurrentHashMap<Int, BuildJob>()

    /**
     * Builds a run without freezing the server: the layout is worked out off the main thread, the world is made,
     * its chunks load in the background, and then the blocks go in [BUILD_BUDGET_NANOS] worth per tick. Only making
     * the world itself still happens in one go. [done] gets the run (or why it failed) on the global region thread.
     */
    private fun build(id: Int, type: InstanceType, level: InstanceDifficulty, done: (Result<Run>) -> Unit) {
        val job = BuildJob()
        builds[id] = job
        val global = Bukkit.getGlobalRegionScheduler()
        fun finish(result: Result<Run>) {
            if (builds.remove(id) !== job) return
            job.task?.cancel()
            if (result.isFailure) job.world?.let { removeWorld(it, job.viaMultiverse, async = true) }
            done(result)
        }
        Bukkit.getAsyncScheduler().runNow(plugin) { _ ->
            val layout = try { layoutFor(type) } catch (failure: Throwable) { global.execute(plugin) { finish(Result.failure(failure)) }; return@runNow }
            global.execute(plugin) {
                if (builds[id] !== job) return@execute
                val world = try { makeWorld(id, type, job) } catch (failure: Throwable) { finish(Result.failure(failure)); return@execute }
                val b = layout.bounds
                val loads = ArrayList<CompletableFuture<*>>()
                for (cx in (b.minX shr 4)..(b.maxX shr 4)) for (cz in (b.minZ shr 4)..(b.maxZ shr 4)) {
                    // Kept loaded until the world is deleted, so nothing built far from the players unloads.
                    loads += world.getChunkAtAsync(cx, cz).thenAccept { it.addPluginChunkTicket(plugin) }
                }
                CompletableFuture.allOf(*loads.toTypedArray()).whenComplete { _, error ->
                    global.execute(plugin) {
                        if (builds[id] !== job) return@execute
                        if (error != null) { finish(Result.failure(error)); return@execute }
                        place(job, world, layout) { error ->
                            finish(if (error != null) Result.failure(error) else runCatching { finishRun(id, type, level, world, layout, job.viaMultiverse) })
                        }
                    }
                }
            }
        }
    }

    private fun layoutFor(type: InstanceType): InstanceLayout {
        val random = Random(ThreadLocalRandom.current().nextLong())
        val size = type.size
        val chests = if (type.rewards.chestsEnabled) type.chestChance else 0
        return when (type.kind) {
            InstanceKind.ARENA -> InstanceGenerator.arena(size.getInt("radius", 18).coerceIn(8, 48), size.getInt("wall-height", 6).coerceIn(3, 20),
                size.getInt("pillars", 4).coerceIn(0, 12), type.palette, random, type.decor)
            InstanceKind.DUNGEON -> {
                val min = size.getInt("room-min", 11).coerceIn(5, 31)
                InstanceGenerator.dungeon(size.getInt("rooms", 8).coerceIn(2, 30), min, size.getInt("room-max", 15).coerceIn(min, 41),
                    size.getInt("height", 6).coerceIn(4, 16), chests, type.palette, random, type.decor)
            }
            InstanceKind.MAZE -> InstanceGenerator.maze(size.getInt("width", 15).coerceIn(3, 60), size.getInt("length", 15).coerceIn(3, 60),
                size.getInt("cell-size", 3).coerceIn(1, 7), size.getInt("wall-height", 4).coerceIn(2, 12),
                size.getBoolean("roof", true), chests, type.palette, random, type.decor)
        }
    }

    private fun makeWorld(id: Int, type: InstanceType, job: BuildJob): World {
        val name = WORLD_PREFIX + nextWorld++
        val difficulty = plugin.mainWorld().difficulty.takeIf { it != Difficulty.PEACEFUL } ?: Difficulty.NORMAL
        // Through Multiverse-Core when it's there (it then knows the world, and its per-world rules apply cleanly),
        // otherwise made directly. Either way it's FemMobs' void generator.
        val viaMultiverse = settings?.useMultiverse == true && MultiverseWorlds.available()
        val world = if (viaMultiverse) MultiverseWorlds.create(name, plugin.name, difficulty)
            else WorldCreator(name).generator(VoidGenerator()).environment(World.Environment.NORMAL).generateStructures(false).createWorld()
                ?: throw IllegalStateException("createWorld returned null")
        job.world = world
        job.viaMultiverse = viaMultiverse
        world.isAutoSave = false
        world.difficulty = difficulty
        world.setGameRule(GameRule.DO_MOB_SPAWNING, false)
        world.setGameRule(GameRule.SPAWN_MONSTERS, false)
        world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, false)
        world.setGameRule(GameRule.DO_WEATHER_CYCLE, false)
        world.setGameRule(GameRule.DO_FIRE_TICK, false)
        world.setGameRule(GameRule.MOB_GRIEFING, false)
        world.setGameRule(GameRule.ANNOUNCE_ADVANCEMENTS, false)
        world.setGameRule(GameRule.KEEP_INVENTORY, type.keepItems)
        world.setGameRule(GameRule.DO_IMMEDIATE_RESPAWN, true)
        world.setGameRule(GameRule.DO_PATROL_SPAWNING, false)
        world.setGameRule(GameRule.DO_TRADER_SPAWNING, false)
        world.time = if (type.kind == InstanceKind.ARENA) 13_000 else 6_000
        return world
    }

    /** Places [layout]'s blocks, then its decorations (after the blocks they sit on), a few milliseconds per tick. */
    private fun place(job: BuildJob, world: World, layout: InstanceLayout, then: (Throwable?) -> Unit) {
        val blocks = layout.blocks.entries.iterator()
        val details = layout.details.entries.iterator()
        val data = HashMap<String, org.bukkit.block.data.BlockData>()
        job.task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { task ->
            val until = System.nanoTime() + BUILD_BUDGET_NANOS
            try {
                while (System.nanoTime() < until) {
                    repeat(256) {
                        when {
                            blocks.hasNext() -> blocks.next().let { (p, material) -> world.getBlockAt(p.x, FLOOR_Y + p.y, p.z).setType(material, false) }
                            details.hasNext() -> details.next().let { (p, text) ->
                                world.getBlockAt(p.x, FLOOR_Y + p.y, p.z).setBlockData(data.getOrPut(text) { Bukkit.createBlockData(text) }, false)
                            }
                            else -> { task.cancel(); then(null); return@runAtFixedRate }
                        }
                    }
                }
            } catch (failure: Throwable) {
                task.cancel()
                then(failure)
            }
        }, 1L, 1L)
    }

    private fun finishRun(id: Int, type: InstanceType, level: InstanceDifficulty, world: World, layout: InstanceLayout, viaMultiverse: Boolean): Run {
        val origin = Location(world, 0.0, FLOOR_Y.toDouble(), 0.0)
        val run = Run(id, type, level, world, layout, origin, viaMultiverse)
        if (type.rewards.chestsEnabled && type.rewards.chestsAtStart) placeChests(run)
        return run
    }

    /** A built run nobody will play (cancelled while it was built): its world goes. */
    private fun discard(run: Run) = removeWorld(run.world, run.viaMultiverse, async = true)

    private fun placeChests(run: Run) {
        val r = run.type.rewards
        run.layout.chests.forEach { pos ->
            val block = run.world.getBlockAt(pos.x, FLOOR_Y + pos.y, pos.z)
            block.setType(Material.CHEST, false)
            val chest = block.state as? Chest ?: return@forEach
            val inventory = chest.blockInventory
            // Harder runs roll more often (3 rolls x 1.5 = 4, and a 50% chance of a 5th) and unlock rarer lines.
            val exact = r.chestRolls * run.difficulty.loot
            val rolls = exact.toInt() + if (run.random.nextDouble() < exact - exact.toInt()) 1 else 0
            val lines = r.loot.filter { it.minTier <= run.difficulty.tier }
            repeat(rolls) {
                var roll = run.random.nextInt(100)
                val line = lines.firstOrNull { roll -= it.chance; roll < 0 } ?: return@repeat
                val amount = line.min + run.random.nextInt(line.max - line.min + 1)
                val slot = run.random.nextInt(inventory.size)
                if (inventory.getItem(slot) == null) inventory.setItem(slot, ItemStack(line.material, amount)) else inventory.addItem(ItemStack(line.material, amount))
            }
        }
    }

    // ---------------------------------------------------------------- the tick (once a second)

    private fun tick() {
        val s = settings ?: return
        val now = System.currentTimeMillis()
        expireChoices(now)
        updateLobbies(now)
        for (run in runs.values.toList()) {
            try {
                tickRun(run, s, now)
            } catch (failure: Throwable) {
                plugin.logger.log(Level.WARNING, "Instance ${run.id} tick failed", failure)
            }
        }
    }

    private fun tickRun(run: Run, s: InstanceSettings, now: Long) {
        // Members who are no longer inside (logged out, teleported away) are out.
        run.members.values.filter { !it.out }.forEach { m ->
            val p = Bukkit.getPlayer(m.id)
            if (p == null || !p.isOnline) { m.out = true }
            else if (p.world != run.world && !p.isDead) { m.out = true; setPendingReturn(m.id, null); p.hideBossBar(run.bar) }
        }
        when (run.state) {
            State.CLEARED -> {
                val left = ((run.returnAt - now) / 1000).coerceAtLeast(0)
                run.bar.name(mini.deserialize(text("bar-cleared", run.type), run.resolver(Placeholder.unparsed("seconds", left.toString()))))
                run.bar.progress((left.toFloat() / s.returnDelaySeconds.coerceAtLeast(1)).coerceIn(0f, 1f))
                if (now >= run.returnAt) end(run)
                return
            }
            State.FAILED, State.ENDED -> return
            State.RUNNING -> {}
        }
        val active = run.active()
        if (active.isEmpty() && now - run.startedAt > 10_000) { fail(run, "fail-everyone-out"); return }
        if (now >= run.endsAt) { fail(run, "fail-time"); return }
        keepInside(run)
        when (run.type.kind) {
            InstanceKind.ARENA -> tickArena(run, now, active.size)
            InstanceKind.DUNGEON -> tickDungeon(run, active.map { it.second })
            InstanceKind.MAZE -> tickMaze(run, active.map { it.second })
        }
        if (run.state != State.RUNNING) return
        val left = if (run.endsAt == Long.MAX_VALUE) null else (run.endsAt - now) / 1000
        val status = mini.deserialize(when (run.type.kind) {
            InstanceKind.ARENA -> text(if (run.wave == 0) "status-ready" else if (run.wave > run.waveCount()) "status-boss" else "status-wave", run.type)
            InstanceKind.DUNGEON -> text(if (run.bossSpawned && !run.bossDead) "status-boss" else "status-rooms", run.type)
            InstanceKind.MAZE -> text(if (run.bossSpawned && !run.bossDead) "status-boss" else "status-maze", run.type)
        }, TagResolver.resolver(
            Placeholder.unparsed("wave", run.wave.coerceAtMost(run.waveCount()).toString()),
            Placeholder.unparsed("waves", run.waveCount().toString()),
            Placeholder.unparsed("rooms", run.activeRooms.size.toString()),
            Placeholder.unparsed("total", run.layout.rooms.size.toString()),
        ))
        run.bar.name(mini.deserialize(text("bar", run.type), run.resolver(
            Placeholder.component("status", status),
            Placeholder.unparsed("mobs", run.alive().toString()),
            Placeholder.unparsed("time", left?.let { "%d:%02d".format(it / 60, it % 60) } ?: "∞"),
        )))
        run.bar.progress(if (left == null) 1f else (left.toFloat() / run.type.timeLimitSeconds).coerceIn(0f, 1f))
    }

    /**
     * Puts the run's mobs that got out back on a spawn spot: vexes fly through walls and the barrier dome, and a
     * boss's summons land a few blocks around it, past the wall when it stands at the edge. A mob outside can't be
     * reached, so its wave never ends and the run runs out of time. An arena is the circle inside its wall, below
     * its roof; a dungeon or maze is its layout's box.
     */
    private fun keepInside(run: Run) {
        if (run.layout.spawns.isEmpty()) return
        val b = run.layout.bounds
        val arena = run.type.kind == InstanceKind.ARENA
        // Same numbers as layoutFor: the floor inside the wall, up to the barrier roof (the stands outside don't count).
        val radius = run.type.size.getInt("radius", 18).coerceIn(8, 48) + 0.5
        val roof = run.type.size.getInt("wall-height", 6).coerceIn(3, 20) + 12
        for (id in run.mobs.toList()) {
            val entity = Bukkit.getEntity(id) ?: continue
            entity.scheduler.run(plugin, { _ ->
                if (!entity.isValid || entity.isDead || run.state != State.RUNNING) return@run
                val l = entity.location
                val x = l.x - run.origin.x; val y = l.y - run.origin.y; val z = l.z - run.origin.z
                val inside = l.world == run.world &&
                    if (arena) y >= -0.5 && y < roof && x * x + z * z <= radius * radius
                    else y >= b.minY - 0.5 && y < b.maxY && x >= b.minX && x < b.maxX + 1 && z >= b.minZ && z < b.maxZ + 1
                if (inside) return@run
                val spot = run.at(run.layout.spawns[ThreadLocalRandom.current().nextInt(run.layout.spawns.size)])
                entity.teleportAsync(spot)
                if (run.strays++ == 0) plugin.logger.info("Instance ${run.id} (${run.type.name}): ${plugin.profileOf(entity)?.key ?: entity.type.name.lowercase()} got outside, put back (later ones aren't logged).")
            }, null)
        }
    }

    private fun Run.waveCount(): Int = if (type.wavesEnabled) type.waves.size else 1

    private fun Run.scaled(base: Int, players: Int, extraPerPlayer: Int): Int =
        (Math.round((base + extraPerPlayer * (players - 1).coerceAtLeast(0)) * difficulty.mobs).toInt()).coerceAtLeast(if (base > 0) 1 else 0)

    /**
     * Waits until the current wave is dead, pauses (5 s before the first, the wave delay after the others), then
     * sends the next; the boss comes after the last wave. Cleared when nothing is left to come and all are dead.
     */
    private fun tickArena(run: Run, now: Long, players: Int) {
        if (run.alive() > 0) return
        val waves = if (run.type.wavesEnabled) run.type.waves
            else listOf(run.type.waves.flatMap { it.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.sum() })
        val boss = run.type.rewards.boss
        val more = run.wave < waves.size || (boss != null && !run.bossSpawned)
        if (!more) { clear(run); return }
        if (run.nextWaveAt == 0L) {
            run.nextWaveAt = now + run.type.waveDelaySeconds * 1000L
            notify(run, "wave-cleared")
            return
        }
        if (now < run.nextWaveAt) return
        run.nextWaveAt = 0L
        if (run.wave < waves.size) {
            val wave = waves[run.wave]
            run.wave++
            val spots = run.layout.spawns.shuffled(run.random)
            var i = 0
            // More players, more mobs (half a wave again per extra player; a scheduled arena scales like its battle).
            val scale = waveScale(run, players)
            wave.forEach { (mob, amount) ->
                val count = Math.round(amount * scale * run.difficulty.mobs).toInt().coerceAtLeast(1)
                repeat(count) { spawn(run, mob, run.at(spots[i++ % spots.size])) }
            }
            if (run.type.wavesEnabled) notify(run, "wave-start", Placeholder.unparsed("wave", run.wave.toString()), Placeholder.unparsed("waves", waves.size.toString()))
        } else {
            run.wave = waves.size + 1
            spawnBoss(run, boss!!, run.at(run.layout.boss))
        }
    }

    /** A dungeon room's mobs (and the boss, in the boss room) appear, with a puff of smoke and a sound. */
    private fun activateRoom(run: Run, room: Room, players: List<Player>) {
        val rooms = run.layout.rooms
        if (!run.activeRooms.add(room.index)) return
        if (room === rooms.first()) return // the start room stays empty
        // Spots not right next to anyone, so nothing appears inside a player.
        val spots = room.spawns.filter { p -> players.none { it.location.distanceSquared(run.at(p)) < 9.0 } }.ifEmpty { room.spawns }.shuffled(run.random)
        if (room === rooms.last() && run.type.rewards.boss != null) {
            spawnBoss(run, run.type.rewards.boss, run.at(run.layout.boss))
        }
        val count = run.scaled(run.type.perRoom, players.size, run.type.extraPerPlayer)
        repeat(count) { i ->
            val at = run.at(spots[i % spots.size])
            spawn(run, run.type.pick(run.random), at)
            run.world.spawnParticle(org.bukkit.Particle.LARGE_SMOKE, at.clone().add(0.0, 1.0, 0.0), 12, 0.3, 0.5, 0.3, 0.02)
        }
        if (count > 0) run.world.playSound(run.at(spots.first()), org.bukkit.Sound.ENTITY_EVOKER_PREPARE_SUMMON, org.bukkit.SoundCategory.HOSTILE, 1.2f, 0.8f)
    }

    /**
     * Every 4 ticks: dungeon rooms a player is walking into. A room wakes when a player is within [ROOM_TRIGGER]
     * blocks of it (in the doorway), so its mobs are there as they step in, even running.
     */
    private fun watchRooms() {
        for (run in runs.values) {
            if (run.state != State.RUNNING || run.type.kind != InstanceKind.DUNGEON || !run.type.progressive) continue
            val players = run.active().map { it.second }
            for (p in players) {
                val l = p.location
                val x = l.x - run.origin.x; val y = l.y - run.origin.y; val z = l.z - run.origin.z
                run.layout.rooms.firstOrNull { room ->
                    room.index !in run.activeRooms && room.area.let { a ->
                        x >= a.minX - ROOM_TRIGGER && x < a.maxX + 1 + ROOM_TRIGGER && z >= a.minZ - ROOM_TRIGGER && z < a.maxZ + 1 + ROOM_TRIGGER &&
                            y >= a.minY - 1 && y < a.maxY + 1
                    }
                }?.let { activateRoom(run, it, players) }
            }
        }
    }

    private fun tickDungeon(run: Run, players: List<Player>) {
        val rooms = run.layout.rooms
        if (!run.type.progressive) rooms.forEach { activateRoom(run, it, players) }
        val boss = run.type.rewards.boss
        if (boss != null) { if (run.bossDead) clear(run) }
        else if (run.activeRooms.size == rooms.size && run.alive() == 0) clear(run)
    }

    private fun tickMaze(run: Run, players: List<Player>) {
        val t = run.type
        val total = run.scaled(t.total, players.size, t.extraPerPlayer)
        if (!t.progressive) {
            if (run.spawned == 0) repeat(total) { spawn(run, t.pick(run.random), run.at(run.layout.spawns[run.random.nextInt(run.layout.spawns.size)])) }
        } else if (run.spawned < total && run.alive() < t.maxAlive && players.isNotEmpty()) {
            // A couple of mobs somewhere ahead: 8-24 blocks from a player, never within 6 of anyone.
            val near = players[run.random.nextInt(players.size)].location
            val spots = run.layout.paths.map { it to run.at(it) }.filter { (_, loc) ->
                val d = loc.distanceSquared(near)
                d in 64.0..576.0 && players.none { it.location.distanceSquared(loc) < 36.0 }
            }
            repeat(minOf(2, total - run.spawned)) {
                if (spots.isNotEmpty()) spawn(run, t.pick(run.random), spots[run.random.nextInt(spots.size)].second)
            }
        }
        val exit = run.layout.exit ?: return
        val boss = t.rewards.boss
        val bossSpot = run.at(run.layout.boss)
        if (boss != null) {
            if (!run.bossSpawned && players.any { it.location.distanceSquared(bossSpot) < 144.0 }) spawnBoss(run, boss, bossSpot)
            if (run.bossDead) clear(run)
        } else if (players.any { p -> exit.contains(p.location.x - run.origin.x, p.location.y - run.origin.y, p.location.z - run.origin.z) }) {
            clear(run)
        }
    }

    // ---------------------------------------------------------------- mobs

    private fun spawn(run: Run, mob: StructureMob, location: Location, isBoss: Boolean = false): LivingEntity? {
        return try {
            val entity = if (mob.profile != null) plugin.spawnProfile(mob.profile, location) { mark(run, it) }
            else {
                @Suppress("UNCHECKED_CAST")
                location.world.spawn(location, mob.type!!.entityClass as Class<LivingEntity>, true) { mark(run, it) }
            }
            if (!entity.isValid) return null
            // Bosses also get tougher with more players, like event bosses.
            val extra = (if (mob.profile?.boss != null) bossScale(run, run.members.values.count { !it.out }) else 1.0) *
                (if (isBoss) run.type.rewards.bossHealth else 1.0)
            own(run, entity, extra)
            entity
        } catch (failure: Throwable) {
            plugin.logger.log(Level.WARNING, "Failed to spawn '${mob.key}' in instance ${run.id}", failure)
            null
        }
    }

    /** The tags of a mob in [run] (before it's in the world, so nothing treats it as a stray first). */
    private fun mark(run: Run, entity: LivingEntity) {
        entity.addScoreboardTag(TAG)
        entity.addScoreboardTag(TYPE_TAG_PREFIX + run.type.key)
        entity.addScoreboardTag(run.fightTag)
        entity.removeWhenFarAway = false
        if (run.type.kind != InstanceKind.ARENA) entity.isGlowing = false
    }

    /** [entity] is one of [run]'s mobs: it counts for the run and gets the difficulty's health ([extra] more for a boss). */
    private fun own(run: Run, entity: LivingEntity, extra: Double = 1.0) {
        val health = run.difficulty.health * extra
        if (health < 1.0) {
            entity.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH)?.let { it.baseValue = (it.baseValue * health).coerceAtLeast(1.0); entity.health = it.value }
        } else if (health > 1.0) healthOf[entity.uniqueId] = health
        run.mobs += entity.uniqueId
        runOfMob[entity.uniqueId] = run
        run.spawned++
    }

    /**
     * A boss in a run summoned a minion (its summon waves): it belongs to the run like the waves' mobs, so it gets
     * the difficulty, counts for the clear and the kills, and is removed with the run. False: the boss isn't in one.
     */
    fun adopt(boss: Entity, minion: LivingEntity): Boolean {
        val run = runOfMob[boss.uniqueId] ?: return false
        if (run.state != State.RUNNING) { minion.remove(); return true }
        mark(run, minion)
        own(run, minion)
        return true
    }

    private fun spawnBoss(run: Run, boss: MobProfile, location: Location) {
        if (run.bossSpawned) return
        run.bossSpawned = true
        val entity = spawn(run, StructureMob(boss.key, boss, null, 1), location, isBoss = true)
        if (entity == null) { run.bossDead = true; return }
        run.bossId = entity.uniqueId
        notify(run, "boss", Placeholder.unparsed("mob", boss.name))
        val with = run.type.rewards.bossWith
        if (with.isNotEmpty()) spawnWithBoss(run, with) else battleOf(run)?.let { spawnEscort(run, it) }
    }

    // ---------------------------------------------------------------- scaling

    /**
     * The server event battle a scheduled boss arena stands in for (the battle with the same boss): the arena then
     * plays like it, with its escort and scaling. Null for runs opened with a key.
     */
    private fun battleOf(run: Run): EventSpec? {
        if (!run.scheduled) return null
        val boss = run.type.rewards.boss ?: return null
        return plugin.eventSpecs.values.firstOrNull { it.boss?.key == boss.key }
    }

    /**
     * Boss health for [players]: a scheduled arena like event bosses (event-scaling in config.yml, with its cap);
     * a key run 55% more per extra player, no cap.
     */
    private fun bossScale(run: Run, players: Int): Double =
        if (run.scheduled) plugin.eventScaling.bossMultiplier(players.coerceAtLeast(1)) else 1 + 0.55 * (players - 1).coerceAtLeast(0)

    /** Wave size for [players]: a scheduled arena like its battle's mobs (mobs-per-player), a key run +50% per extra player. */
    private fun waveScale(run: Run, players: Int): Double =
        if (run.scheduled) plugin.eventScaling.mobMultiplier(players.coerceAtLeast(1), battleOf(run)?.mobsPerPlayer) else 1 + (players - 1).coerceAtLeast(0) / 2.0

    /** The arena's own `boss.with` mobs, scaled like its waves, along the arena's edge. */
    private fun spawnWithBoss(run: Run, with: List<Pair<StructureMob, Int>>) {
        val scale = waveScale(run, run.active().size) * run.difficulty.mobs
        val spots = run.layout.spawns.shuffled(run.random)
        var i = 0
        with.forEach { (mob, amount) ->
            repeat(Math.round(amount * scale).toInt().coerceAtLeast(1)) { spawn(run, mob, run.at(spots[i++ % spots.size])) }
        }
    }

    /** A scheduled arena's boss comes with its battle's escort (scaled the same way), along the arena's edge. */
    private fun spawnEscort(run: Run, battle: EventSpec) {
        val scale = waveScale(run, run.active().size) * run.difficulty.mobs
        val picks = if (battle.exact) battle.roster.flatMap { e -> List(Math.round(e.amount!! * scale).toInt()) { e.profile } }
            else List(Math.round(battle.mobs * scale).toInt()) { battle.pickProfile() }
        val spots = run.layout.spawns.shuffled(run.random)
        picks.forEachIndexed { i, profile -> spawn(run, StructureMob(profile.key, profile, null, 1), run.at(spots[i % spots.size])) }
    }

    /** From the plugin's death listener. */
    fun onDeath(entity: LivingEntity, killer: Player?) {
        val run = runOfMob.remove(entity.uniqueId)
        healthOf.remove(entity.uniqueId)
        if (run != null) {
            run.mobs.remove(entity.uniqueId)
            killer?.let { k -> run.members[k.uniqueId]?.let { it.kills++ } }
            if (entity.uniqueId == run.bossId) {
                run.bossDead = true
                notify(run, "boss-defeated", Placeholder.unparsed("mob", plugin.profileOf(entity)?.name ?: entity.name),
                    Placeholder.unparsed("killer", killer?.name ?: t("instances.the-party")))
            }
        }
        // Key drops from bosses, anywhere.
        val s = settings ?: return
        if (!available) return
        val profile = plugin.profileOf(entity) ?: return
        val drop = s.keyDrops[profile.key] ?: return
        if (ThreadLocalRandom.current().nextInt(100) >= drop.chance) return
        val type = s.types[drop.type] ?: return
        val level = s.difficulties[drop.difficulty] ?: return
        val winner = entity.persistentDataContainer.get(NamespacedKey("femmobs", "loot_winner"), PersistentDataType.STRING)
            ?.let { runCatching { Bukkit.getPlayer(UUID.fromString(it)) }.getOrNull() } ?: killer ?: return
        winner.scheduler.run(plugin, {
            giveKey(winner, type, level, 1)
            say(winner, "key-dropped", Placeholder.unparsed("type", type.name), Placeholder.unparsed("mob", profile.name), Placeholder.parsed("difficulty", level.label))
        }, null)
    }

    // ---------------------------------------------------------------- endings

    private fun clear(run: Run) {
        if (run.state != State.RUNNING) return
        val s = settings!!
        run.state = State.CLEARED
        finishReport(run, "cleared", won = true)
        run.returnAt = System.currentTimeMillis() + s.returnDelaySeconds * 1000L
        run.bar.color(BossBar.Color.GREEN)
        val active = run.active()
        active.forEach { (_, p) ->
            p.showTitle(Title.title(mini.deserialize(text("clear-title", run.type), run.resolver()),
                mini.deserialize(text("clear-subtitle", run.type), run.resolver(Placeholder.unparsed("seconds", s.returnDelaySeconds.toString())))))
        }
        // A summary in chat for the players inside, and optionally one for the whole server.
        val best = run.members.values.maxByOrNull { it.kills }
        val summary = run.resolver(
            Placeholder.unparsed("time", duration((System.currentTimeMillis() - run.startedAt) / 1000)),
            Placeholder.unparsed("players", run.members.values.joinToString(", ") { it.name }),
            Placeholder.unparsed("player", best?.takeIf { it.kills > 0 }?.name ?: "nobody"),
            Placeholder.unparsed("kills", (best?.kills ?: 0).toString()),
            Placeholder.unparsed("seconds", s.returnDelaySeconds.toString()),
        )
        text("clear-chat", run.type).takeIf { it.isNotEmpty() }?.let { t -> active.forEach { (_, p) -> p.sendMessage(mini.deserialize(t, summary)) } }
        text("clear-broadcast", run.type).takeIf { it.isNotEmpty() }?.let { t -> Bukkit.getServer().sendMessage(mini.deserialize(t, summary)) }
        // The rest of the mobs go.
        run.mobs.toList().forEach { id -> Bukkit.getEntity(id)?.remove(); runOfMob.remove(id) }
        run.mobs.clear()
        val r = run.type.rewards
        if (r.chestsEnabled && !r.chestsAtStart) placeChests(run)
        if (r.commandsEnabled) {
            val top = run.members.values.filter { it.kills > 0 }.maxByOrNull { it.kills }?.id
            run.members.values.forEach { m ->
                val p = Bukkit.getPlayer(m.id) ?: return@forEach
                val scale = run.difficulty.rewards
                val got = RewardCommands.run(plugin, r.everyone, p, scale).toMutableList()
                if (m.id == top) got += RewardCommands.run(plugin, r.top, p, scale).map { text("top-killer-suffix", run.type).replace("<items>", it) }
                if (got.isNotEmpty()) say(p, "rewards", run.type, Placeholder.unparsed("items", got.joinToString(", ")), Placeholder.unparsed("type", run.type.name),
                    Placeholder.parsed("difficulty", run.difficulty.label))
            }
        }
        if (!run.scheduled) startCooldown(run.cooldownType)
        plugin.logger.info("Instance ${run.id} (${run.type.name}) cleared by ${run.members.values.joinToString(", ") { "${it.name} (${it.kills} kills)" }}.")
        if (s.returnDelaySeconds <= 0) end(run)
    }

    private fun fail(run: Run, reason: String) {
        if (run.state != State.RUNNING) return
        run.state = State.FAILED
        finishReport(run, reason.removePrefix("fail-"), won = false)
        run.members.values.forEach { m -> Bukkit.getPlayer(m.id)?.let { say(it, reason, run.type, Placeholder.unparsed("type", run.type.name), Placeholder.parsed("difficulty", run.difficulty.label)) } }
        if (!run.preview && !run.scheduled) startCooldown(run.cooldownType)
        plugin.logger.info("Instance ${run.id} (${run.type.name}) failed: $reason.")
        if (!run.preview) text("fail-broadcast", run.type).takeIf { it.isNotEmpty() }?.let { t ->
            Bukkit.getServer().sendMessage(mini.deserialize(t, run.resolver(Placeholder.unparsed("players", run.members.values.joinToString(", ") { it.name }))))
        }
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, { end(run) }, 60L)
    }

    // ---------------------------------------------------------------- fight reports

    /**
     * Runs get fight reports like events (plugins/FemMobs/fights, /femmobs fights), so the arena bosses, which the
     * schedule now sends players to instead of battles out in the world, can still be balanced from real fights.
     * The whole instance world is the fight, so the range is everything.
     */
    private fun beginReport(run: Run) {
        if (run.preview) return
        plugin.fights.begin(run.fightTag, run.type.key, run.type.name, run.type.kind.name.lowercase(), run.world, run.origin.x, run.origin.z, 100_000)
    }

    private fun finishReport(run: Run, outcome: String, won: Boolean) {
        val players = run.members.size.coerceAtLeast(1)
        val bossExtra = if (run.type.rewards.boss != null) bossScale(run, players) * run.type.rewards.bossHealth else 1.0
        val mobScale = run.difficulty.mobs * (if (run.type.kind == InstanceKind.ARENA) waveScale(run, players) else 1.0)
        plugin.fights.finish(run.fightTag, outcome, won, players, run.difficulty.health * bossExtra, mobScale,
            run.spawned, run.alive(), run.members.mapValues { it.value.kills },
            linkedMapOf("instance-difficulty" to run.difficulty.key, "scheduled" to run.scheduled, "boss-killed" to run.bossDead,
                "boss-damage-multiplier" to run.difficulty.damage * run.type.rewards.bossDamage))
    }

    private fun startCooldown(type: InstanceType) {
        if (type.cooldownMinutes <= 0) return
        cooldowns[type.key] = System.currentTimeMillis() + type.cooldownMinutes * 60_000
        saveData()
    }

    /** Everyone back to where they were, then the world goes. */
    private fun end(run: Run) {
        if (run.state == State.ENDED) return
        run.state = State.ENDED
        run.members.values.forEach { m ->
            val p = Bukkit.getPlayer(m.id)
            if (p != null && p.isOnline) {
                p.hideBossBar(run.bar)
                if (p.world == run.world) {
                    if (p.isDead) p.spigot().respawn()
                    p.teleportAsync(m.returnTo).thenAccept { moved -> if (moved) setPendingReturn(m.id, null) }
                } else setPendingReturn(m.id, null)
            }
            // Offline: their return stays saved for when they join.
        }
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, { close(run, async = true) }, 40L)
    }

    private fun close(run: Run, async: Boolean) {
        runs.remove(run.id)
        run.mobs.forEach { runOfMob.remove(it) }
        val fallback = plugin.mainWorld().spawnLocation
        run.world.players.forEach { p -> p.hideBossBar(run.bar); p.teleport(run.members[p.uniqueId]?.returnTo ?: fallback) }
        removeWorld(run.world, run.viaMultiverse, async)
    }

    private fun removeWorld(world: World, viaMultiverse: Boolean, async: Boolean) {
        if (viaMultiverse && runCatching { MultiverseWorlds.delete(world.name, plugin.logger) }
                .onFailure { plugin.logger.log(Level.WARNING, "Multiverse couldn't delete ${world.name}", it) }.getOrDefault(false)) return
        val folder = world.worldFolder
        if (!Bukkit.unloadWorld(world, false)) {
            plugin.logger.warning("Couldn't unload ${world.name}; it will be deleted on the next start.")
            return
        }
        if (async) Bukkit.getAsyncScheduler().runNow(plugin) { deleteFolder(folder) } else deleteFolder(folder)
    }

    private fun deleteFolder(folder: File) {
        runCatching { folder.walkBottomUp().forEach { it.delete() } }
            .onFailure { plugin.logger.log(Level.WARNING, "Couldn't delete ${folder.path}", it) }
    }

    // ---------------------------------------------------------------- player events

    private fun runOfWorld(world: World): Run? = runs.values.firstOrNull { it.world == world }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onPlayerDeath(event: PlayerDeathEvent) {
        val run = runOfWorld(event.player.world) ?: return
        val member = run.members[event.player.uniqueId] ?: return
        if (run.type.keepItems) {
            event.keepInventory = true
            event.keepLevel = true
            event.drops.clear()
            event.droppedExp = 0
        }
        member.livesLeft--
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onRespawn(event: PlayerRespawnEvent) {
        val run = runs.values.firstOrNull { it.members[event.player.uniqueId]?.out == false } ?: return
        val member = run.members[event.player.uniqueId]!!
        if (run.state == State.RUNNING && member.livesLeft >= 0) {
            event.respawnLocation = run.at(run.layout.start)
            say(event.player, if (member.livesLeft == 0) "last-life" else "lives", run.type, Placeholder.unparsed("lives", member.livesLeft.toString()))
        } else {
            member.out = true
            event.respawnLocation = member.returnTo
            setPendingReturn(member.id, null)
            event.player.hideBossBar(run.bar)
            if (run.state == State.RUNNING) say(event.player, "out", run.type)
        }
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        lobbies.values.filter { it.leader == event.player.uniqueId }.forEach { cancelLobby(it, refund = true) }
        lobbies.values.forEach { it.joined.remove(event.player.uniqueId) }
        choices.values.filter { it.player == event.player.uniqueId }.forEach { choices.remove(it.id); give(event.player, it.refund) }
        runs.values.forEach { run -> run.members[event.player.uniqueId]?.let { if (!it.out) it.out = true } }
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player
        val back = pendingReturn(player.uniqueId) ?: return
        // A run they left can't be rejoined; send them back where they came from.
        player.scheduler.runDelayed(plugin, {
            if (inside(player.uniqueId) == null) player.teleportAsync(back).thenAccept { moved -> if (moved) setPendingReturn(player.uniqueId, null) }
        }, null, 5L)
    }

    @EventHandler
    fun onChangedWorld(event: PlayerChangedWorldEvent) {
        val run = runOfWorld(event.from) ?: return
        val member = run.members[event.player.uniqueId] ?: return
        if (!member.out) { member.out = true; event.player.hideBossBar(run.bar) }
        setPendingReturn(member.id, null)
    }

    /**
     * Difficulty in fights: instance mobs take less damage when they should have more health (no 1024 cap), and
     * deal more (or less) damage, arrows and abilities included.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDamage(event: org.bukkit.event.entity.EntityDamageEvent) {
        healthOf[event.entity.uniqueId]?.let { event.damage = event.damage / it }
        if (event !is org.bukkit.event.entity.EntityDamageByEntityEvent || event.entity !is Player) return
        val damager = event.damager
        val source = (damager as? org.bukkit.entity.Projectile)?.shooter as? Entity ?: damager
        val run = runOfMob[source.uniqueId] ?: return
        event.damage = event.damage * run.difficulty.damage * (if (source.uniqueId == run.bossId) run.type.rewards.bossDamage else 1.0)
    }

    // Nothing in an instance can be broken or built on (the maze walls are the point), and buckets can't be used.
    @EventHandler(ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) { if (runOfWorld(event.block.world) != null && event.player.gameMode != GameMode.CREATIVE) event.isCancelled = true }
    @EventHandler(ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) { if (runOfWorld(event.block.world) != null && event.player.gameMode != GameMode.CREATIVE) event.isCancelled = true }
    @EventHandler(ignoreCancelled = true)
    fun onBucket(event: PlayerBucketEmptyEvent) { if (runOfWorld(event.block.world) != null && event.player.gameMode != GameMode.CREATIVE) event.isCancelled = true }
    // Nor filled: no taking water, lava or powder snow out of an instance, the decoration cauldrons included.
    @EventHandler(ignoreCancelled = true)
    fun onBucketFill(event: org.bukkit.event.player.PlayerBucketFillEvent) { if (runOfWorld(event.block.world) != null && event.player.gameMode != GameMode.CREATIVE) event.isCancelled = true }
    @EventHandler(ignoreCancelled = true)
    fun onCauldron(event: org.bukkit.event.block.CauldronLevelChangeEvent) {
        val player = event.entity as? Player ?: return
        if (runOfWorld(event.block.world) != null && player.gameMode != GameMode.CREATIVE) event.isCancelled = true
    }
    @EventHandler(ignoreCancelled = true)
    fun onExplode(event: EntityExplodeEvent) { if (runOfWorld(event.location.world) != null) event.blockList().clear() }
    @EventHandler(ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) { if (runOfWorld(event.block.world) != null) event.blockList().clear() }

    /** Instance mobs aren't announced server-wide when they're bosses; the run tells its own players. */
    fun isInstanceMob(entity: Entity): Boolean = TAG in entity.scoreboardTags

    // ---------------------------------------------------------------- helpers

    private fun give(player: Player, item: ItemStack) {
        player.inventory.addItem(item).values.forEach { player.world.dropItemNaturally(player.location, it) }
    }

    private fun notify(run: Run, key: String, vararg extra: TagResolver) {
        val text = text(key, run.type).takeIf { it.isNotEmpty() } ?: return
        val line = mini.deserialize(text, run.resolver(*extra))
        run.active().forEach { (_, p) -> p.sendMessage(line) }
    }

    private fun text(key: String, type: InstanceType?): String = settings?.messages?.get(key, type) ?: ""

    private fun say(target: CommandSender, key: String, vararg extra: TagResolver) = say(target, key, null, *extra)

    private fun say(target: CommandSender, key: String, type: InstanceType?, vararg extra: TagResolver) {
        val text = text(key, type).takeIf { it.isNotEmpty() } ?: return
        val line = mini.deserialize(Msg.prefix + text, TagResolver.resolver(*extra))
        if (target is Player) target.scheduler.run(plugin, { target.sendMessage(line) }, null) else target.sendMessage(line)
    }

    private fun duration(seconds: Long): String = when {
        seconds >= 3600 -> t("units.short-hours", "h" to seconds / 3600, "m" to seconds % 3600 / 60)
        seconds >= 60 -> t("units.short-minutes", "m" to seconds / 60, "s" to seconds % 60)
        else -> t("units.short-seconds", "s" to seconds)
    }

    // ---------------------------------------------------------------- commands

    private val typeSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        settings?.types?.keys?.filter { it.startsWith(builder.remainingLowerCase) }?.forEach(builder::suggest)
        builder.buildFuture()
    }

    private val difficultySuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        settings?.difficulties?.keys?.filter { it.startsWith(builder.remainingLowerCase) }?.forEach(builder::suggest)
        builder.buildFuture()
    }

    /** /instance: join and leave for everyone; the rest for admins. */
    fun command(isAdmin: (CommandSender) -> Boolean): LiteralArgumentBuilder<CommandSourceStack> {
        fun admin(node: LiteralArgumentBuilder<CommandSourceStack>) = node.requires { isAdmin(it.sender) }
        return Commands.literal("instance")
            .executes { ctx -> help(ctx.source.sender, isAdmin(ctx.source.sender)); 1 }
            .then(Commands.literal("join")
                .executes { ctx -> (ctx.source.executor as? Player)?.let { joinOpen(it) }; 1 }
                .then(Commands.argument("id", IntegerArgumentType.integer(1)).suggests(lobbySuggestions).executes { ctx ->
                    (ctx.source.executor as? Player)?.let { join(it, IntegerArgumentType.getInteger(ctx, "id")) }; 1
                }))
            .then(Commands.literal("leave").executes { ctx ->
                val player = ctx.source.executor as? Player ?: return@executes 0
                val run = inside(player.uniqueId) ?: run { say(player, "not-in"); return@executes 0 }
                val member = run.members[player.uniqueId]!!
                member.out = true
                player.hideBossBar(run.bar)
                player.teleportAsync(member.returnTo).thenAccept { if (it) setPendingReturn(player.uniqueId, null) }
                say(player, "left", run.type, Placeholder.unparsed("type", run.type.name))
                1
            })
            .then(Commands.literal("go").then(Commands.argument("id", IntegerArgumentType.integer(1)).executes { ctx ->
                (ctx.source.executor as? Player)?.let { startNow(it, IntegerArgumentType.getInteger(ctx, "id")) }; 1
            }))
            .then(Commands.literal("difficulty").then(Commands.argument("id", IntegerArgumentType.integer(1))
                .then(Commands.argument("level", StringArgumentType.word()).executes { ctx ->
                    (ctx.source.executor as? Player)?.let { choose(it, IntegerArgumentType.getInteger(ctx, "id"), StringArgumentType.getString(ctx, "level")) }; 1
                })))
            .then(admin(Commands.literal("start")).then(Commands.argument("type", StringArgumentType.word()).suggests(typeSuggestions)
                .executes { ctx -> startCommand(ctx.source.sender, StringArgumentType.getString(ctx, "type"), null, ctx.source.executor as? Player) }
                .then(Commands.argument("difficulty", StringArgumentType.word()).suggests(difficultySuggestions)
                    .executes { ctx -> startCommand(ctx.source.sender, StringArgumentType.getString(ctx, "type"), StringArgumentType.getString(ctx, "difficulty"), ctx.source.executor as? Player) }
                    .then(Commands.argument("player", ArgumentTypes.player()).executes { ctx ->
                        val target = ctx.getArgument("player", PlayerSelectorArgumentResolver::class.java).resolve(ctx.source).firstOrNull()
                        startCommand(ctx.source.sender, StringArgumentType.getString(ctx, "type"), StringArgumentType.getString(ctx, "difficulty"), target)
                    }))))
            .then(admin(Commands.literal("key")).then(Commands.argument("player", ArgumentTypes.player())
                .then(Commands.argument("type", StringArgumentType.word()).suggests(typeSuggestions)
                    .then(Commands.argument("difficulty", StringArgumentType.word()).suggests(difficultySuggestions)
                        .executes { ctx -> keyCommand(ctx.source.sender, ctx.getArgument("player", PlayerSelectorArgumentResolver::class.java).resolve(ctx.source).firstOrNull(),
                            StringArgumentType.getString(ctx, "type"), StringArgumentType.getString(ctx, "difficulty"), 1) }
                        .then(Commands.argument("amount", IntegerArgumentType.integer(1, 64)).executes { ctx ->
                            keyCommand(ctx.source.sender, ctx.getArgument("player", PlayerSelectorArgumentResolver::class.java).resolve(ctx.source).firstOrNull(),
                                StringArgumentType.getString(ctx, "type"), StringArgumentType.getString(ctx, "difficulty"), IntegerArgumentType.getInteger(ctx, "amount"))
                        })))))
            .then(admin(Commands.literal("list")).executes { ctx -> list(ctx.source.sender); 1 })
            .then(admin(Commands.literal("types")).executes { ctx -> types(ctx.source.sender); 1 })
            .then(admin(Commands.literal("stop"))
                .executes { ctx -> stopOnly(ctx.source.sender); 1 }
                .then(Commands.argument("which", StringArgumentType.word()).suggests(runSuggestions).executes { ctx ->
                    stopWhich(ctx.source.sender, StringArgumentType.getString(ctx, "which")); 1
                }))
            .then(admin(Commands.literal("cooldown"))
                .executes { ctx -> cooldownList(ctx.source.sender); 1 }
                .then(Commands.literal("list").executes { ctx -> cooldownList(ctx.source.sender); 1 })
                .then(Commands.literal("reset").then(Commands.argument("type", StringArgumentType.word()).suggests(cooldownSuggestions)
                    .executes { ctx ->
                        val key = StringArgumentType.getString(ctx, "type").lowercase()
                        if (key == "all") { val n = cooldowns.size; cooldowns.clear(); saveData(); plugin.tellText(ctx.source.sender, "admin.instances.cooldowns-reset", "count" to n); return@executes 1 }
                        if (cooldowns.remove(key) == null) plugin.tellText(ctx.source.sender, "admin.instances.no-cooldown-for", "type" to key)
                        else { saveData(); plugin.tellText(ctx.source.sender, "admin.instances.cooldown-reset", "type" to key) }
                        1
                    })))
    }

    private fun startCommand(sender: CommandSender, typeKey: String, levelKey: String?, player: Player?): Int {
        if (!available) { plugin.tellText(sender, if (folia) "admin.instances.folia" else "admin.instances.off"); return 0 }
        val s = settings!!
        val type = s.types[typeKey.lowercase()] ?: run { plugin.tellText(sender, "admin.instances.unknown-type", "type" to typeKey, "types" to s.types.keys.joinToString(", ")); return 0 }
        val level = (levelKey?.lowercase() ?: type.difficulties.first()).let { key ->
            s.difficulties[key]?.takeIf { key in type.difficulties }
                ?: run { plugin.tellText(sender, "admin.instances.bad-difficulty", "type" to type.name, "difficulty" to key, "difficulties" to type.difficulties.joinToString(", ")); return 0 }
        }
        if (player == null) {
            // From the console without a player: a dry run that builds the structure in its world, logs what it made,
            // then fails (nobody inside) and is cleaned up like any run. Checks generation and cleanup end to end.
            val rolled = type.pool.mapNotNull { s.types[it]?.takeIf { t -> t.enabled } }.randomOrNull()
            val started = System.currentTimeMillis()
            build(freeId(), rolled ?: type, level) { result ->
                val run = result.getOrElse { failure ->
                    plugin.logger.log(Level.SEVERE, "Preview of ${type.name} failed", failure); plugin.tellText(sender, "admin.instances.preview-failed", "type" to type.name, "error" to failure.message)
                    return@build
                }
                run.cooldownType = type
                run.preview = true
                runs[run.id] = run
                val b = run.layout.bounds
                plugin.tellText(sender, "admin.instances.preview-built", "id" to run.id, "type" to run.type.name,
                    "rolled" to if (run.type != type) Texts.parse("admin.instances.preview-rolled", "pool" to type.name) else Component.empty(),
                    "difficulty" to level.key, "world" to run.world.name, "blocks" to run.layout.blocks.size, "size" to "${b.maxX - b.minX + 1}x${b.maxZ - b.minZ + 1}",
                    "spawns" to run.layout.spawns.size, "chests" to run.layout.chests.size, "rooms" to run.layout.rooms.size,
                    "seconds" to (System.currentTimeMillis() - started) / 1000.0)
            }
            plugin.tellText(sender, "admin.instances.preview-building", "type" to type.name, "difficulty" to level.key)
            return 1
        }
        // A key they're still picking a difficulty for goes back: the admin's start replaces it.
        choices.values.filter { it.player == player.uniqueId }.forEach { choices.remove(it.id); player.scheduler.run(plugin, { _ -> give(player, it.refund) }, null) }
        if (problem(player, type, ignoreCooldown = true)) return 0
        openLobby(player, type, level, null)
        plugin.tellText(sender, "admin.instances.starting", "type" to type.name, "difficulty" to level.key, "player" to player.name)
        return 1
    }

    private fun keyCommand(sender: CommandSender, player: Player?, typeKey: String, levelKey: String, amount: Int): Int {
        val s = settings ?: return 0
        val type = s.types[typeKey.lowercase()] ?: run { plugin.tellText(sender, "admin.instances.unknown-type", "type" to typeKey, "types" to s.types.keys.joinToString(", ")); return 0 }
        val level = s.difficulties[levelKey.lowercase()]?.takeIf { it.key in type.difficulties }
            ?: run { plugin.tellText(sender, "admin.instances.bad-difficulty", "type" to type.name, "difficulty" to levelKey, "difficulties" to type.difficulties.joinToString(", ")); return 0 }
        if (player == null) { plugin.tellText(sender, "admin.instances.unknown-player"); return 0 }
        giveKey(player, type, level, amount)
        plugin.tellText(sender, "admin.instances.gave-keys", "player" to player.name, "amount" to amount, "type" to type.name, "difficulty" to level.key)
        return 1
    }

    private fun list(sender: CommandSender) {
        val now = System.currentTimeMillis()
        if (runs.isEmpty() && lobbies.isEmpty()) sender.sendMessage(Msg.text("admin.instances.list-empty", tone = Msg.Tone.MUTED))
        else sender.sendMessage(Msg.text("admin.instances.list-title", "runs" to runs.size, "lobbies" to lobbies.size, tone = Msg.Tone.INFO))
        runs.values.sortedBy { it.id }.forEach { run ->
            val players = run.active().joinToString(", ") { it.second.name }.ifEmpty { t("admin.instances.nobody-inside") }
            val left = if (run.endsAt == Long.MAX_VALUE) t("admin.instances.no-limit") else t("admin.instances.time-left", "time" to duration(((run.endsAt - now) / 1000).coerceAtLeast(0)))
            val progress = when (run.type.kind) {
                InstanceKind.ARENA -> if (run.bossSpawned) t("admin.instances.progress-boss") else t("admin.instances.progress-wave", "wave" to run.wave, "waves" to run.waveCount())
                InstanceKind.DUNGEON -> t("admin.instances.progress-rooms", "rooms" to run.activeRooms.size, "total" to run.layout.rooms.size)
                InstanceKind.MAZE -> t("admin.instances.progress-maze")
            }
            val tags = listOfNotNull(t("admin.instances.tag-scheduled").takeIf { run.scheduled }, t("admin.instances.tag-preview").takeIf { run.preview }).joinToString(", ")
            sender.sendMessage(Msg.entry("#${run.id} ${run.type.name}", "${run.difficulty.key}${if (tags.isNotEmpty()) " ($tags)" else ""} · ${run.state.name.lowercase()} · " +
                t("admin.instances.run-details", "players" to players, "progress" to progress, "mobs" to run.alive(), "left" to left),
                "/instance stop ${run.id}", hover = t("admin.click-to-fill", "command" to "/instance stop ${run.id}")))
        }
        lobbies.values.sortedBy { it.id }.forEach { l ->
            val who = (listOfNotNull(l.leader?.let { Bukkit.getPlayer(it)?.name }) + l.joined.mapNotNull { Bukkit.getPlayer(it)?.name }).joinToString(", ")
                .ifEmpty { t("admin.instances.nobody-yet") }
            sender.sendMessage(Msg.entry("#${l.id} ${l.type.name}", "${l.difficulty.key}${if (l.scheduled) " (${t("admin.instances.tag-scheduled")})" else ""} · " +
                t("admin.instances.lobby-details", "players" to who, "seconds" to ((l.startsAt - now) / 1000).coerceAtLeast(0)),
                "/instance stop ${l.id}", hover = t("admin.click-to-fill", "command" to "/instance stop ${l.id}")))
        }
        cooldownList(sender, quietWhenNone = true)
    }

    private fun cooldownList(sender: CommandSender, quietWhenNone: Boolean = false) {
        val now = System.currentTimeMillis()
        val running = cooldowns.filterValues { it > now }
        if (running.isEmpty()) { if (!quietWhenNone) sender.sendMessage(Msg.text("admin.instances.no-cooldowns", tone = Msg.Tone.MUTED)); return }
        sender.sendMessage(Msg.text("admin.instances.cooldowns", tone = Msg.Tone.INFO))
        running.entries.sortedBy { it.value }.forEach { (key, until) ->
            sender.sendMessage(Msg.entry(settings?.types?.get(key)?.name ?: key, t("admin.instances.time-left", "time" to duration((until - now) / 1000)),
                "/instance cooldown reset $key", hover = t("admin.click-to-fill", "command" to "/instance cooldown reset $key")))
        }
    }

    private fun types(sender: CommandSender) {
        val s = settings ?: run { plugin.tellText(sender, "admin.instances.not-loaded"); return }
        val now = System.currentTimeMillis()
        sender.sendMessage(Msg.text("admin.instances.types-title", "count" to s.types.size, tone = Msg.Tone.INFO))
        s.types.values.sortedWith(compareBy({ it.kind.ordinal }, { it.key })).forEach { type ->
            val cooldown = (cooldowns[type.key] ?: 0).takeIf { it > now }?.let { t("admin.instances.recharging", "time" to duration((it - now) / 1000)) }
                ?: if (type.cooldownMinutes > 0) t("admin.instances.cooldown-minutes", "minutes" to type.cooldownMinutes) else t("admin.instances.no-cooldown")
            val boss = type.rewards.boss?.let { t("admin.instances.type-boss", "boss" to it.name) }
                ?: if (type.pool.isNotEmpty()) t("admin.instances.type-pool", "count" to type.pool.size) else ""
            sender.sendMessage(Msg.entry(type.key, "${type.name}${if (type.enabled) "" else t("admin.instances.type-off")} · ${type.kind.name.lowercase()}$boss · " +
                "${type.difficulties.joinToString("/")} · $cooldown",
                "/instance start ${type.key} ${type.difficulties.first()}", hover = t("admin.click-to-fill", "command" to "/instance start ${type.key}")))
        }
    }

    /** /instance join without an id: the open lobby there is, or a Bedrock form / scheduled one if there are several. */
    private fun joinOpen(player: Player) {
        val open = lobbies.values.toList()
        if (open.size > 1 && Bedrock.isBedrock(player) && BedrockForms.usable()) {
            val now = System.currentTimeMillis()
            val buttons = open.sortedBy { it.id }.map { lobby ->
                val secs = ((lobby.startsAt - now) / 1000).coerceAtLeast(0)
                val diff = BedrockForms.text(mini.deserialize(lobby.difficulty.label))
                BedrockForms.Button("#${lobby.id} ${lobby.type.name}", "$diff · starts in ${secs}s") {
                    Bukkit.getGlobalRegionScheduler().execute(plugin) { join(player, lobby.id) }
                }
            }
            if (BedrockForms.simple(player, t("instances.help-title"), "", buttons)) return
        }
        val pick = open.singleOrNull() ?: open.filter { it.scheduled }.maxByOrNull { it.id }
        if (pick == null) {
            if (open.isEmpty()) say(player, "no-lobby")
            else player.reply("instances.several-open", "command" to "/instance join <id>", "runs" to open.joinToString(", ") { "#${it.id} ${it.type.name}" }, tone = Msg.Tone.MUTED)
            return
        }
        join(player, pick.id)
    }

    /** /instance stop on its own: the only run or lobby there is, else the list to pick from. */
    private fun stopOnly(sender: CommandSender) {
        val active = runs.values.filter { it.state == State.RUNNING }.map { it.id } + lobbies.keys
        if (active.size == 1) stopOne(sender, active.single()) else list(sender)
    }

    /** /instance stop <number | type | all>. */
    private fun stopWhich(sender: CommandSender, which: String) {
        if (which.equals("all", true)) { stopAll(sender); return }
        which.toIntOrNull()?.let { stopOne(sender, it); return }
        val key = which.lowercase()
        val ids = runs.values.filter { it.state == State.RUNNING && (it.type.key == key || it.cooldownType.key == key) }.map { it.id } +
            lobbies.values.filter { it.type.key == key }.map { it.id }
        if (ids.isEmpty()) { plugin.tellText(sender, "admin.instances.nothing-called", "what" to which); return }
        ids.forEach { stopOne(sender, it) }
    }

    private fun stopOne(sender: CommandSender, id: Int) {
        runs[id]?.let { run -> fail(run, "fail-stopped"); plugin.tellText(sender, "admin.instances.stopping", "id" to run.id, "type" to run.type.name); return }
        lobbies[id]?.let { l ->
            cancelLobby(l, refund = true)
            plugin.tellText(sender, "admin.instances.cancelled", "id" to l.id, "type" to l.type.name,
                "key" to if (l.refund != null) Texts.parse("admin.instances.key-back") else Component.empty())
            return
        }
        plugin.tellText(sender, "admin.instances.no-such", "id" to id)
    }

    private fun stopAll(sender: CommandSender) {
        val r = runs.values.filter { it.state == State.RUNNING }
        val l = lobbies.values.toList()
        r.forEach { fail(it, "fail-stopped") }
        l.forEach { cancelLobby(it, refund = true) }
        plugin.tellText(sender, "admin.instances.stopped-all", "runs" to r.size, "lobbies" to l.size)
    }

    private val lobbySuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        lobbies.keys.map { it.toString() }.filter { it.startsWith(builder.remaining) }.forEach(builder::suggest)
        builder.buildFuture()
    }
    private val runSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        val active = runs.values.filter { it.state == State.RUNNING }
        (active.map { it.id.toString() } + lobbies.keys.map { it.toString() } + active.map { it.cooldownType.key } + lobbies.values.map { it.type.key } + "all")
            .distinct().filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }
    private val cooldownSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        (listOf("all") + cooldowns.keys).filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    private fun help(sender: CommandSender, admin: Boolean) {
        sender.sendMessage(Msg.text("instances.help-title", tone = Msg.Tone.INFO))
        sender.sendMessage(Msg.commandText("/instance join [id]", "instances.help-join", fill = "/instance join"))
        sender.sendMessage(Msg.commandText("/instance leave", "instances.help-leave", fill = "/instance leave"))
        if (!admin) return
        sender.sendMessage(Msg.commandText("/instance list", "admin.instances.help-list", fill = "/instance list"))
        sender.sendMessage(Msg.commandText("/instance types", "admin.instances.help-types", fill = "/instance types"))
        sender.sendMessage(Msg.commandText("/instance start <type> [difficulty] [player]", "admin.instances.help-start"))
        sender.sendMessage(Msg.commandText("/instance key <player> <type> <difficulty> [amount]", "admin.instances.help-key"))
        sender.sendMessage(Msg.commandText("/instance stop <id|all>", "admin.instances.help-stop", fill = "/instance stop "))
        sender.sendMessage(Msg.commandText("/instance cooldown [list|reset <type|all>]", "admin.instances.help-cooldown", fill = "/instance cooldown"))
        sender.sendMessage(Msg.detailText("admin.instances.help-arenas"))
    }

    companion object {
        const val TAG = "femmobs.instance"
        const val TYPE_TAG_PREFIX = "femmobs.instance."
        const val WORLD_PREFIX = "femmobs_instance_"
        /** A dungeon room wakes when a player is this many blocks from it. */
        const val ROOM_TRIGGER = 3
        /** The y the floor players stand on is at, in an instance world. */
        const val FLOOR_Y = 64
        /** How long each tick may spend placing a run's blocks (8 ms of the tick's 50). */
        const val BUILD_BUDGET_NANOS = 8_000_000L
    }
}
