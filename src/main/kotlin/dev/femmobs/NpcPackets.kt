package dev.femmobs

import com.mojang.datafixers.util.Pair
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket
import net.minecraft.network.protocol.game.ClientboundBundlePacket
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket
import net.minecraft.network.syncher.EntityDataSerializers
import net.minecraft.network.syncher.SynchedEntityData
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.phys.Vec3
import org.bukkit.Location
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.craftbukkit.entity.CraftEntityType
import org.bukkit.craftbukkit.entity.CraftPlayer
import org.bukkit.entity.Player
import java.util.UUID

/**
 * An NPC that exists only as packets, like FancyNpcs: a server entity object that is never added to the world (no
 * ticking, no saving, no chunk loading), configured through its Bukkit wrapper and shown to each nearby player.
 * Clicks on it arrive as Paper's PlayerUseUnknownEntityEvent with [id].
 */
class PacketNpc private constructor(val spec: NpcSpec, private val entity: Entity) {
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
        packets += ClientboundAddEntityPacket(entity.id, entity.uuid, entity.x, entity.y, entity.z, entity.xRot, entity.yRot,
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

    fun hide(player: Player) = send(player, ClientboundRemoveEntitiesPacket(entity.id))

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
         * equipment, ...) before anything is sent. Null if the type can't be made.
         */
        fun create(spec: NpcSpec, location: Location, uuid: UUID, configure: (org.bukkit.entity.Entity) -> Unit): PacketNpc? {
            val level = (location.world as CraftWorld).handle
            val entity = CraftEntityType.bukkitToMinecraft(spec.type).create(level, EntitySpawnReason.COMMAND) ?: return null
            entity.setUUID(uuid)
            entity.snapTo(location.x, location.y, location.z, location.yaw, location.pitch)
            entity.setYHeadRot(location.yaw)
            if (entity is LivingEntity) entity.setYBodyRot(location.yaw)
            configure(entity.bukkitEntity)
            return PacketNpc(spec, entity)
        }
    }
}
