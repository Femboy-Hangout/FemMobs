package dev.femmobs

import com.destroystokyo.paper.event.entity.PreSpawnerSpawnEvent
import org.bukkit.NamespacedKey
import org.bukkit.block.CreatureSpawner
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason
import org.bukkit.persistence.PersistentDataType
import java.util.concurrent.ConcurrentHashMap

/**
 * FemItems' mob spawners (`/femitems spawner`): a vanilla spawner with a FemMobs mob id on the block. The vanilla
 * spawner decides when and where; this swaps the plain mob for the profile. Runs on the spawner's region thread.
 */
class SpawnerFeature(private val plugin: FemMobsPlugin) : Listener {
    private val warned = ConcurrentHashMap.newKeySet<String>()

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onSpawner(event: PreSpawnerSpawnEvent) {
        val spawner = event.spawnerLocation.block.getState(false) as? CreatureSpawner ?: return
        val mob = spawner.persistentDataContainer.get(MOB_KEY, PersistentDataType.STRING) ?: return
        event.isCancelled = true
        val profile = plugin.profileFor(mob)
        if (profile == null) {
            if (warned.add(mob)) plugin.logger.warning("A mob spawner wants '$mob', which isn't a mob here (anymore). It spawns nothing.")
            return
        }
        if (profile.boss != null) {
            if (warned.add(mob)) plugin.logger.warning("A mob spawner wants '$mob', which is a boss. Bosses can't go in spawners, so it spawns nothing.")
            return
        }
        plugin.spawnProfile(profile, event.spawnLocation, SpawnReason.SPAWNER) {
            // Like any spawner mob, it goes away when nobody is near, whatever the profile says.
            it.removeWhenFarAway = true
        }
    }

    companion object {
        /** Written by FemItems (MobSpawners.kt) on the placed spawner. */
        val MOB_KEY = NamespacedKey("femitems", "spawner_mob")
    }
}
