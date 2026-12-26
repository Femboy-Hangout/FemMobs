package dev.femmobs

import com.google.common.collect.ImmutableMultimap
import com.mojang.authlib.GameProfile
import com.mojang.authlib.properties.Property
import com.mojang.authlib.properties.PropertyMap
import com.mojang.datafixers.util.Pair
import io.papermc.paper.adventure.PaperAdventure
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket
import net.minecraft.network.protocol.game.ClientboundBundlePacket
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket
import net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket
import net.minecraft.network.syncher.EntityDataSerializers
import net.minecraft.network.syncher.SynchedEntityData
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.level.GameType
import net.minecraft.world.phys.Vec3
import net.minecraft.world.scores.PlayerTeam
import net.minecraft.world.scores.Scoreboard
import net.minecraft.world.scores.Team
import org.bukkit.Location
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.craftbukkit.entity.CraftEntityType
import org.bukkit.craftbukkit.entity.CraftPlayer
import org.bukkit.entity.Player
import java.util.EnumSet
import java.util.Optional
import java.util.UUID

/**
 * What makes an NPC a player to the client: its skin, and the team that carries its name, glow color and collision
 * (a player's own name is at most 16 plain characters, so the profile's name is invisible and the team shows [name]).
 */
class PlayerLook(val skin: SkinService.Texture?, val name: Component, val color: NamedTextColor?)

/**
 * An NPC that exists only as packets, like FancyNpcs: a server entity object that is never added to the world (no
 * ticking, no saving, no chunk loading), configured through its Bukkit wrapper and shown to each nearby player.
 * With a [look] it's sent as a player (list entry, entity, team), which every client version and Bedrock can show;
 * mannequins only exist since 1.21.9. Clicks on it arrive as Paper's PlayerUseUnknownEntityEvent with [id].
 */
class PacketNpc private constructor(val spec: NpcSpec, private val entity: Entity, private val look: PlayerLook?) {
    /** New for every build, so a copy a client kept can't block the next one. Mannequins keep theirs (server teams). */
    private val clientId: UUID = if (look != null) UUID.randomUUID() else entity.uuid
    /** Color codes only: invisible, and different for every NPC. */
    private val profileName = clientId.toString().replace("-", "").take(8).map { "\u00a7$it" }.joinToString("")
    private val team: PlayerTeam? = look?.let { l ->
        PlayerTeam(Scoreboard(), "npc-" + clientId.toString().replace("-", "").take(12)).apply {
            players.add(profileName)
            setPlayerPrefix(PaperAdventure.asVanilla(l.name))
            l.color?.let { setColor(Optional.ofNullable(PaperAdventure.asVanilla(it))) }
            nameTagVisibility = if (spec.showName) Team.Visibility.ALWAYS else Team.Visibility.NEVER
            collisionRule = if (spec.collidable) Team.CollisionRule.ALWAYS else Team.CollisionRule.NEVER
        }
    }
    /** The client-side entity id (unique: taken from the server's own entity counter). */
    val id: Int get() = entity.id
    val world: String = spec.world
    val x = spec.x
    val y = spec.y
    val z = spec.z
    /** Paper's key for the chunk the NPC stands in (see Player.isChunkSent). */
    val chunkKey: Long = org.bukkit.Chunk.getChunkKey(Math.floor(x).toInt() shr 4, Math.floor(z).toInt() shr 4)
    /** Eye height above [y], scale included. */
    val eyeHeight: Double = entity.eyeHeight.toDouble()

    /** Sends the NPC, replacing any copy the client still has: Geyser may ignore an add for an id it already knows. */
    fun show(player: Player) {
        val packets = ArrayList<Packet<in ClientGamePacketListener>>()
        packets += ClientboundRemoveEntitiesPacket(entity.id)
        if (look != null && team != null) {
            val skin = look.skin?.let { PropertyMap(ImmutableMultimap.of("textures", Property("textures", it.value, it.signature))) }
            val profile = if (skin != null) GameProfile(clientId, profileName, skin) else GameProfile(clientId, profileName)
            // Not listed in the tab list; the client needs the entry to know the player it's about to get.
            packets += ClientboundPlayerInfoUpdatePacket(EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER),
                ClientboundPlayerInfoUpdatePacket.Entry(clientId, profile, false, 0, GameType.SURVIVAL, null, true, -1, null))
            packets += ClientboundSetPlayerTeamPacket.createAddOrModifyPacket(team, true)
        }
        packets += ClientboundAddEntityPacket(entity.id, clientId, entity.x, entity.y, entity.z, entity.xRot, entity.yRot,
            entity.type, 0, Vec3.ZERO, entity.yHeadRot.toDouble())
        entity.entityData.nonDefaultValues?.let { packets += ClientboundSetEntityDataPacket(entity.id, it) }
        if (entity is LivingEntity) {
            val items = EquipmentSlot.entries.map { Pair(it, entity.getItemBySlot(it).copy()) }.filter { !it.second.isEmpty }
            if (items.isNotEmpty()) packets += ClientboundSetEquipmentPacket(entity.id, items)
            val attributes = entity.attributes.syncableAttributes
            if (attributes.isNotEmpty()) packets += ClientboundUpdateAttributesPacket(entity.id, attributes)
        }
        send(player, ClientboundBundlePacket(packets))
    }

    fun hide(player: Player) {
        val packets = ArrayList<Packet<in ClientGamePacketListener>>()
        packets += ClientboundRemoveEntitiesPacket(entity.id)
        if (team != null) {
            packets += ClientboundPlayerInfoRemovePacket(listOf(clientId))
            packets += ClientboundSetPlayerTeamPacket.createRemovePacket(team)
        }
        send(player, ClientboundBundlePacket(packets))
    }

    /** True when [forgetEntry] has something to do. */
    val hasEntry get() = look != null

    /** Drops the player list entry once the client has loaded the skin (older clients would list it). */
    fun forgetEntry(player: Player) = send(player, ClientboundPlayerInfoRemovePacket(listOf(clientId)))

    /** Goes up with every [describe], so each player's view knows when to send the new line. */
    @Volatile var lineVersion = 0
        private set

    /** Changes the small line under the name (mannequins only). [sendLine] shows it to a player who has the NPC already. */
    @Synchronized
    fun describe(line: net.kyori.adventure.text.Component?) {
        (entity.bukkitEntity as? org.bukkit.entity.Mannequin)?.description = line
        lineVersion++
    }

    /** Everything but the flags, which hold this player's own glow. */
    fun sendLine(player: Player) {
        val data = entity.entityData.nonDefaultValues?.filter { it.id != FLAGS }.orEmpty()
        if (data.isNotEmpty()) send(player, ClientboundSetEntityDataPacket(entity.id, data))
    }

    /** Makes the NPC glow (or stop) for this player only, keeping its other flags. Its team decides the color. */
    fun glow(player: Player, on: Boolean) {
        val flags = (entity.entityData.nonDefaultValues?.firstOrNull { it.id == FLAGS }?.value as? Byte ?: 0).toInt()
        val value = if (on) flags or GLOWING else flags and GLOWING.inv()
        send(player, ClientboundSetEntityDataPacket(entity.id, listOf(SynchedEntityData.DataValue(FLAGS, EntityDataSerializers.BYTE, value.toByte()))))
    }

    /** Turns head and body to [yaw]/[pitch] for this player only. */
    fun look(player: Player, yaw: Float, pitch: Float) {
        val packets = ArrayList<Packet<in ClientGamePacketListener>>()
        packets += ClientboundMoveEntityPacket.Rot(entity.id, angle(yaw), angle(pitch), true)
        packets += ClientboundRotateHeadPacket(entity, angle(yaw))
        send(player, ClientboundBundlePacket(packets))
    }

    private fun send(player: Player, packet: Packet<*>) {
        runCatching { (player as CraftPlayer).handle.connection.send(packet) }
    }

    companion object {
        /** Entity data slot 0: the shared flags byte; 0x40 is "glowing". */
        private const val FLAGS = 0
        private const val GLOWING = 0x40

        fun angle(degrees: Float): Byte = Math.floorMod((degrees * 256f / 360f).toInt(), 256).toByte()

        /**
         * Builds the entity for [spec] at [location]; [configure] sets it up through the Bukkit API (name, skin,
         * equipment, ...) before anything is sent. With a [look] it's a player. Null if the type can't be made.
         */
        fun create(spec: NpcSpec, location: Location, uuid: UUID, look: PlayerLook?, configure: (org.bukkit.entity.Entity) -> Unit): PacketNpc? {
            val level = (location.world as CraftWorld).handle
            val entity: Entity = if (look != null) {
                ServerPlayer(level.server, level, GameProfile(uuid, "npc"), ClientInformation.createDefault()).also {
                    // Every second skin layer (hat, jacket, sleeves, trousers).
                    it.entityData.set(net.minecraft.world.entity.Avatar.DATA_PLAYER_MODE_CUSTOMISATION, 0x7f.toByte())
                }
            } else CraftEntityType.bukkitToMinecraft(spec.type).create(level, EntitySpawnReason.COMMAND) ?: return null
            entity.setUUID(uuid)
            entity.snapTo(location.x, location.y, location.z, location.yaw, location.pitch)
            entity.setYHeadRot(location.yaw)
            if (entity is LivingEntity) entity.setYBodyRot(location.yaw)
            configure(entity.bukkitEntity)
            return PacketNpc(spec, entity, look)
        }
    }
}
