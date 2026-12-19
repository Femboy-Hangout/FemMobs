package dev.femmobs

import org.bukkit.Bukkit
import org.bukkit.Difficulty
import org.bukkit.GameMode
import org.bukkit.World
import org.mvplugins.multiverse.core.MultiverseCoreApi
import org.mvplugins.multiverse.core.world.options.CreateWorldOptions
import org.mvplugins.multiverse.core.world.options.DeleteWorldOptions
import java.util.logging.Logger

/**
 * Instance worlds through Multiverse-Core 5 (when it's installed): it makes each world with FemMobs' void
 * generator (`FemMobsPlugin.getDefaultWorldGenerator`) and deletes it again, so Multiverse knows every world on
 * the server and its worlds.yml stays clean. Every call is guarded: without Multiverse-Core these classes are never
 * loaded and FemMobs makes the worlds itself.
 */
object MultiverseWorlds {
    /** Multiverse-Core 5 is installed and ready. */
    fun available(): Boolean = runCatching {
        Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core") && MultiverseCoreApi.isLoaded()
    }.getOrDefault(false)

    /** Makes a hidden, void instance world named [name]; throws with Multiverse's reason when it can't. */
    fun create(name: String, generator: String, difficulty: Difficulty): World {
        val manager = MultiverseCoreApi.get().worldManager
        val attempt = manager.createWorld(
            CreateWorldOptions.worldName(name)
                .environment(World.Environment.NORMAL)
                .generator(generator)
                .generateStructures(false)
                .useSpawnAdjust(false)
                .doFolderCheck(false)
        )
        if (attempt.isFailure) throw IllegalStateException("Multiverse couldn't create $name: ${attempt.failureMessage}")
        val world = attempt.get()
        // Not loaded again after a restart (FemMobs deletes leftovers), hidden from /mv list, and no Multiverse
        // rule fights the run: survival, no PVP, no weather.
        world.setAutoLoad(false)
        world.setHidden(true)
        world.setKeepSpawnInMemory(false)
        world.setAdjustSpawn(false)
        world.setAllowWeather(false)
        world.setGameMode(GameMode.SURVIVAL)
        world.setPvp(false)
        world.setDifficulty(difficulty)
        world.setAllowAdvancementGrant(false)
        manager.saveWorldsConfig()
        return world.bukkitWorld.getOrNull() ?: throw IllegalStateException("Multiverse made $name but it isn't loaded")
    }

    /** Deletes an instance world (loaded or not) and its folder through Multiverse; false if it doesn't know it. */
    fun delete(name: String, logger: Logger): Boolean {
        val manager = MultiverseCoreApi.get().worldManager
        val world = manager.getWorld(name).orNull ?: return false
        val attempt = manager.deleteWorld(DeleteWorldOptions.world(world))
        if (attempt.isFailure) { logger.warning("Multiverse couldn't delete $name: ${attempt.failureMessage}"); return false }
        manager.saveWorldsConfig()
        return true
    }

    /** Names of the worlds Multiverse knows that start with [prefix] (leftovers after a crash). */
    fun worldsStartingWith(prefix: String): List<String> =
        MultiverseCoreApi.get().worldManager.worlds.map { it.name }.filter { it.startsWith(prefix) }
}
