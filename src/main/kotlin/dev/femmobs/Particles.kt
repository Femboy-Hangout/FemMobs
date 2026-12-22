package dev.femmobs

import org.bukkit.Particle

/**
 * A particle by its name (case doesn't matter), or null when this server has no such particle. Names a newer
 * Minecraft removed fall back to the closest one it still has, so a config written for 26.3 keeps loading on 26.4
 * (26.4 dropped ITEM_SNOWBALL).
 */
fun particleOf(name: String): Particle? {
    val upper = name.trim().uppercase().removePrefix("MINECRAFT:")
    runCatching { return Particle.valueOf(upper) }
    return PARTICLE_FALLBACKS[upper]?.let { runCatching { Particle.valueOf(it) }.getOrNull() }
}

/** Removed particle name -> the one used instead. */
private val PARTICLE_FALLBACKS = mapOf("ITEM_SNOWBALL" to "SNOWFLAKE")
