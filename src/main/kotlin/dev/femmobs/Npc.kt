package dev.femmobs

import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.EntityType
import org.bukkit.entity.Pose
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import java.io.File
import java.util.Base64
import java.util.logging.Logger

/**
 * One NPC from npcs.yml. Immutable: edits make a copy, so region threads always read a complete NPC.
 * [actions] run on right-click; with none, the NPC opens [dialog], else its FemQuests [quest], else sends to [server].
 */
data class NpcSpec(
    val id: String,
    val name: String,
    val type: EntityType = EntityType.MANNEQUIN,
    /** Player name, `texture:<value>[:<signature>]`, or null for the default look. */
    val skin: String? = null,
    val slim: Boolean = false,
    val world: String,
    val x: Double, val y: Double, val z: Double,
    val yaw: Float, val pitch: Float,
    val showName: Boolean = true,
    /** Mannequins only: the small line under the name ("NPC" in vanilla). Null hides it. */
    val description: String? = null,
    val lookAtPlayers: Boolean = true,
    val lookDistance: Double = 6.0,
    val glowing: Boolean = false,
    val glowColor: NamedTextColor? = null,
    val scale: Double = 1.0,
    val pose: Pose? = null,
    val collidable: Boolean = false,
    val equipment: Map<EquipmentSlot, ItemStack> = emptyMap(),
    val dialog: String? = null,
    val quest: String? = null,
    /** A server on the proxy: its player count or maintenance shows instead of [description]. */
    val server: String? = null,
    val actions: List<String> = emptyList(),
    val cooldownMs: Long = 1000,
    val permission: String? = null,
    /** Blocks around it that can't be changed: 0 = none, null = `npcs.protect-radius` when it has a [quest], else none. */
    val protect: Int? = null,
) {
    /** Null while the NPC isn't placed yet (no `location:` in npcs.yml; `/npc movehere` places it). */
    fun location(): Location? = if (!placed) null else Bukkit.getWorld(world)?.let { Location(it, x, y, z, yaw, pitch) }
    val placed get() = world.isNotBlank()

    /** Stands at [location], facing its direction but looking straight ahead (not at the ground the admin looked at). */
    fun at(location: Location) = copy(world = location.world.name, x = location.x, y = location.y, z = location.z,
        yaw = location.yaw, pitch = 0f)
}

class NpcStore(private val file: File, private val logger: Logger) {
    fun load(): Map<String, NpcSpec> {
        if (!file.exists()) return emptyMap()
        val yaml = YamlConfiguration.loadConfiguration(file)
        val root = yaml.getConfigurationSection("npcs") ?: return emptyMap()
        val result = LinkedHashMap<String, NpcSpec>()
        for (id in root.getKeys(false)) {
            val s = root.getConfigurationSection(id) ?: continue
            runCatching { result[id] = read(id, s) }.onFailure { logger.warning("npcs.yml: skipping '$id': ${it.message}") }
        }
        return result
    }

    private fun read(id: String, s: ConfigurationSection): NpcSpec {
        val loc = s.getConfigurationSection("location")
        val equipment = LinkedHashMap<EquipmentSlot, ItemStack>()
        s.getConfigurationSection("equipment")?.let { eq ->
            for (slot in eq.getKeys(false)) {
                val key = slotOf(slot) ?: run { logger.warning("npcs.yml: '$id' unknown equipment slot '$slot'"); null } ?: continue
                runCatching { readItem(eq.get(slot))?.let { equipment[key] = it } }
                    .onFailure { logger.warning("npcs.yml: '$id' equipment $slot unreadable: ${it.message}") }
            }
        }
        return NpcSpec(
            id = id,
            name = s.getString("name") ?: id,
            type = s.getString("type")?.let { EntityType.valueOf(it.uppercase()) } ?: EntityType.MANNEQUIN,
            skin = s.getString("skin")?.takeIf { it.isNotBlank() },
            slim = s.getBoolean("slim", false),
            world = loc?.getString("world") ?: "",
            x = loc?.getDouble("x") ?: 0.0, y = loc?.getDouble("y") ?: 0.0, z = loc?.getDouble("z") ?: 0.0,
            yaw = loc?.getDouble("yaw")?.toFloat() ?: 0f, pitch = loc?.getDouble("pitch")?.toFloat() ?: 0f,
            showName = s.getBoolean("show-name", true),
            description = s.getString("description")?.takeIf { it.isNotBlank() },
            lookAtPlayers = s.getBoolean("look-at-players", true),
            lookDistance = s.getDouble("look-distance", 6.0),
            glowing = s.getBoolean("glowing", false),
            glowColor = s.getString("glow-color")?.let { NamedTextColor.NAMES.value(it.lowercase()) },
            scale = s.getDouble("scale", 1.0),
            pose = s.getString("pose")?.let { Pose.valueOf(it.uppercase()) },
            collidable = s.getBoolean("collidable", false),
            equipment = equipment,
            dialog = s.getString("dialog")?.takeIf { it.isNotBlank() },
            quest = s.getString("quest")?.takeIf { it.isNotBlank() },
            server = s.getString("server")?.takeIf { it.isNotBlank() },
            actions = s.getStringList("actions"),
            cooldownMs = (s.getDouble("cooldown-seconds", 1.0) * 1000).toLong(),
            permission = s.getString("permission")?.takeIf { it.isNotBlank() },
            protect = if (s.contains("protect")) s.getInt("protect").coerceIn(0, NpcZones.MAX_RADIUS) else null,
        )
    }

    fun save(npcs: Collection<NpcSpec>) {
        val yaml = YamlConfiguration()
        yaml.options().setHeader(listOf(
            "FemMobs NPCs. Edit with /npc ..., or by hand followed by /femmobs reload.",
            "See README.md (NPCs) for every option.",
        ))
        for (n in npcs.sortedBy { it.id }) {
            val p = "npcs.${n.id}"
            yaml.set("$p.name", n.name)
            yaml.set("$p.type", n.type.name)
            yaml.set("$p.skin", n.skin)
            if (n.slim) yaml.set("$p.slim", true)
            if (n.placed) {
                yaml.set("$p.location.world", n.world)
                yaml.set("$p.location.x", round(n.x)); yaml.set("$p.location.y", round(n.y)); yaml.set("$p.location.z", round(n.z))
                yaml.set("$p.location.yaw", round(n.yaw.toDouble())); yaml.set("$p.location.pitch", round(n.pitch.toDouble()))
            }
            yaml.set("$p.show-name", n.showName)
            yaml.set("$p.description", n.description)
            yaml.set("$p.look-at-players", n.lookAtPlayers)
            if (n.lookDistance != 6.0) yaml.set("$p.look-distance", n.lookDistance)
            yaml.set("$p.glowing", n.glowing)
            yaml.set("$p.glow-color", n.glowColor?.toString())
            if (n.scale != 1.0) yaml.set("$p.scale", n.scale)
            yaml.set("$p.pose", n.pose?.name)
            if (n.collidable) yaml.set("$p.collidable", true)
            n.equipment.forEach { (slot, item) -> yaml.set("$p.equipment.${slotName(slot)}", writeItem(item)) }
            yaml.set("$p.dialog", n.dialog)
            yaml.set("$p.quest", n.quest)
            yaml.set("$p.server", n.server)
            if (n.actions.isNotEmpty()) yaml.set("$p.actions", n.actions)
            yaml.set("$p.cooldown-seconds", n.cooldownMs / 1000.0)
            yaml.set("$p.permission", n.permission)
            yaml.set("$p.protect", n.protect)
        }
        file.parentFile.mkdirs()
        file.writeText(yaml.saveToString())
    }

    private fun round(v: Double) = Math.round(v * 100) / 100.0

    companion object {
        private val SLOTS = mapOf(
            "hand" to EquipmentSlot.HAND, "main_hand" to EquipmentSlot.HAND, "mainhand" to EquipmentSlot.HAND,
            "off_hand" to EquipmentSlot.OFF_HAND, "offhand" to EquipmentSlot.OFF_HAND,
            "head" to EquipmentSlot.HEAD, "helmet" to EquipmentSlot.HEAD, "chest" to EquipmentSlot.CHEST,
            "chestplate" to EquipmentSlot.CHEST, "legs" to EquipmentSlot.LEGS, "leggings" to EquipmentSlot.LEGS,
            "feet" to EquipmentSlot.FEET, "boots" to EquipmentSlot.FEET,
        )
        fun slotOf(name: String): EquipmentSlot? = SLOTS[name.lowercase()]
        fun slotName(slot: EquipmentSlot) = if (slot == EquipmentSlot.OFF_HAND) "off_hand" else slot.name.lowercase()

        /**
         * A material name (`IRON_AXE`), a potion as `POTION:<type>` (`SPLASH_POTION:healing`, colored by its type),
         * Paper's binary item as base64 (anything with a name, enchants, ...), or a Bukkit item section.
         */
        fun readItem(value: Any?): ItemStack? = when (value) {
            null -> null
            is ItemStack -> value
            is String -> potion(value) ?: org.bukkit.Material.matchMaterial(value)?.let { ItemStack(it) }
                ?: ItemStack.deserializeBytes(Base64.getDecoder().decode(value))
            else -> error("not an item")
        }?.takeUnless { it.type.isAir }

        private fun potion(value: String): ItemStack? {
            val (material, type) = value.split(':', limit = 2).takeIf { it.size == 2 } ?: return null
            val item = ItemStack(org.bukkit.Material.matchMaterial(material)?.takeIf { it.name.endsWith("POTION") || it == org.bukkit.Material.TIPPED_ARROW } ?: return null)
            val potionType = org.bukkit.Registry.POTION.get(org.bukkit.NamespacedKey.minecraft(type.lowercase())) ?: error("unknown potion '$type'")
            item.editMeta(org.bukkit.inventory.meta.PotionMeta::class.java) { it.basePotionType = potionType }
            return item
        }

        /** Plain single items are written as their material name (potions as `POTION:<type>`), so npcs.yml stays hand-editable. */
        fun writeItem(item: ItemStack): String {
            if (item.amount == 1 && item.isSimilar(ItemStack(item.type))) return item.type.name
            val type = (item.itemMeta as? org.bukkit.inventory.meta.PotionMeta)?.basePotionType
            if (type != null && item.amount == 1 && runCatching { item.isSimilar(potion("${item.type.name}:${type.key.key}")) }.getOrDefault(false)) {
                return "${item.type.name}:${type.key.key}"
            }
            return Base64.getEncoder().encodeToString(item.serializeAsBytes())
        }
    }
}
