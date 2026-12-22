package dev.femmobs

import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.inventory.ItemStack

/**
 * A particle by its name (case doesn't matter), or null when this server has no such particle. 26.4 removed the
 * ITEM_SNOWBALL particle; the same look is the ITEM particle showing a snowball, so on 26.4 ITEM_SNOWBALL becomes ITEM
 * and [particleData] hands it the snowball. On 26.3 ITEM_SNOWBALL is used as it is.
 */
fun particleOf(name: String): Particle? {
    val upper = name.trim().uppercase().removePrefix("MINECRAFT:")
    runCatching { return Particle.valueOf(upper) }
    return PARTICLE_FALLBACKS[upper]?.let { runCatching { Particle.valueOf(it) }.getOrNull() }
}

/** The data a particle from [particleOf] needs (the snowball for ITEM); null for particles that take none. */
fun particleData(particle: Particle): Any? = if (particle == Particle.ITEM) ItemStack(Material.SNOWBALL) else null

/** Removed particle name -> the one that looks the same. */
private val PARTICLE_FALLBACKS = mapOf("ITEM_SNOWBALL" to "ITEM")
