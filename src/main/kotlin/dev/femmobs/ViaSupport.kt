package dev.femmobs

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional ViaVersion protocol detection, isolated from [ViaVersionBridge] (which imports `com.viaversion.*`).
 *
 * Public signatures reference only JDK and Bukkit types so FemMobs boots and runs cleanly with or without ViaVersion.
 * Used to gracefully degrade modern-only Java features (such as 1.21.6+ native Dialog windows) for older clients.
 */
object ViaSupport {
    /** Minecraft 1.16 (protocol 735): first Java version with RGB/hex chat colors. */
    const val PROTOCOL_HEX_COLORS = 735

    /** Minecraft 1.21.4 (protocol 769): first Java version with `item_model` components. */
    const val PROTOCOL_ITEM_MODEL = 769

    /** Minecraft 1.21.6 (protocol 771): first Java version with native Dialog screens (`player.showDialog`). */
    const val PROTOCOL_DIALOGS = 771

    /** Minecraft 1.21.9 (protocol 773): first Java version with native Mannequin entities. */
    const val PROTOCOL_MANNEQUIN = 773

    @Volatile private var plugin: Plugin? = null
    private val warned = ConcurrentHashMap.newKeySet<String>()

    fun init(plugin: Plugin) { this.plugin = plugin }

    fun available(): Boolean = runCatching { Bukkit.getPluginManager().isPluginEnabled("ViaVersion") }.getOrDefault(false)

    /** One line for the startup log, probing ViaVersion once so broken hooks show up immediately. */
    fun status(): String {
        if (!available()) return "ViaVersion isn't installed: Java clients use native server features."
        val version = Bukkit.getPluginManager().getPlugin("ViaVersion")?.pluginMeta?.version ?: "?"
        return try {
            ViaVersionBridge.protocolVersion(UUID(0, 0))
            "ViaVersion protocol support is on (ViaVersion $version)."
        } catch (e: Throwable) {
            "ViaVersion $version is installed but FemMobs couldn't use it ($e)."
        }
    }

    /** Short status line for `/femmobs status`, e.g. "ViaVersion 5.13.2" or "none". */
    fun summary(): String {
        val installed = available()
        val version = if (installed) Bukkit.getPluginManager().getPlugin("ViaVersion")?.pluginMeta?.version else null
        return formatViaSummary(installed, version)
    }

    /** Returns the player's Java protocol version, or `-1` when ViaVersion is absent or doesn't know this player. */
    fun protocolVersion(player: Player): Int {
        if (!available()) return -1
        return try {
            ViaVersionBridge.protocolVersion(player.uniqueId)
        } catch (e: Throwable) {
            warnOnce("version", "ViaVersion couldn't read protocol version for ${player.name}", e)
            -1
        }
    }

    fun protocolName(player: Player): String? {
        if (!available()) return null
        return try {
            ViaVersionBridge.protocolName(player.uniqueId)
        } catch (e: Throwable) {
            warnOnce("name", "ViaVersion couldn't read version name for ${player.name}", e)
            null
        }
    }

    fun supportsHexColors(protocol: Int): Boolean = protocol <= 0 || protocol >= PROTOCOL_HEX_COLORS
    fun supportsItemModel(protocol: Int): Boolean = protocol <= 0 || protocol >= PROTOCOL_ITEM_MODEL
    fun supportsDialogs(protocol: Int): Boolean = protocol <= 0 || protocol >= PROTOCOL_DIALOGS
    fun supportsMannequin(protocol: Int): Boolean = protocol <= 0 || protocol >= PROTOCOL_MANNEQUIN

    fun supportsHexColors(player: Player): Boolean = !Bedrock.isBedrock(player) && supportsHexColors(protocolVersion(player))
    fun supportsItemModel(player: Player): Boolean = !Bedrock.isBedrock(player) && supportsItemModel(protocolVersion(player))
    fun supportsDialogs(player: Player): Boolean = !Bedrock.isBedrock(player) && supportsDialogs(protocolVersion(player))

    /** Human-readable Java client description for `/npc debug`, e.g. "Java (1.21.4 / protocol 769)" or "Java". */
    fun describeJava(player: Player): String = formatJavaClientDescription(protocolVersion(player), protocolName(player))

    private fun warnOnce(key: String, message: String, e: Throwable) {
        if (!warned.add(key)) return
        plugin?.logger?.warning("$message: $e")
    }
}

/** Isolated ViaVersion API bridge: only loaded when `ViaVersion` is enabled. */
internal object ViaVersionBridge {
    fun protocolVersion(uuid: UUID): Int {
        val api = com.viaversion.viaversion.api.Via.getAPI()
        val version = runCatching { api.getPlayerProtocolVersion(uuid) }.getOrNull()
        if (version != null && version.isKnown) return version.version
        return api.getPlayerVersion(uuid)
    }

    fun protocolName(uuid: UUID): String? {
        val version = runCatching { com.viaversion.viaversion.api.Via.getAPI().getPlayerProtocolVersion(uuid) }.getOrNull() ?: return null
        return if (version.isKnown) version.name else null
    }
}

internal fun formatViaSummary(installed: Boolean, version: String?): String {
    if (!installed) return "none"
    val clean = version?.trim()?.takeIf { it.isNotEmpty() }
    return if (clean == null) "ViaVersion" else "ViaVersion $clean"
}

internal fun formatJavaClientDescription(protocol: Int, versionName: String?): String {
    val clean = versionName?.trim()?.takeIf { it.isNotEmpty() && !it.equals("UNKNOWN", ignoreCase = true) }
    return when {
        clean != null && protocol > 0 -> "Java ($clean / protocol $protocol)"
        protocol > 0 -> "Java (protocol $protocol)"
        else -> "Java"
    }
}
