package dev.femmobs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.logging.Level

/**
 * NPC skins from images, the way FancyNpcs does it: a skin like `miner.png` (a file in plugins/FemMobs/skins/)
 * or an image URL is uploaded to MineSkin, which returns a texture signed by Mojang that every client shows.
 * Results are cached in skin-cache.yml by the image's SHA-256 and the arm model, so each image is uploaded once;
 * changing the image uploads it again. Uploads run one at a time on their own thread and wait out rate limits.
 */
class SkinService(
    private val plugin: FemMobsPlugin,
    dataFolder: File,
    /** Called (any thread) when an image skin's texture becomes available, so NPCs wearing it can respawn. */
    private val onReady: (skin: String, slim: Boolean) -> Unit,
) {
    data class Texture(val value: String, val signature: String?)

    val folder = File(dataFolder, "skins")
    private val cacheFile = File(dataFolder, "skin-cache.yml")
    /** "<sha256>:<variant>" → texture, from MineSkin. */
    private val byHash = ConcurrentHashMap<String, Texture>()
    /** "<skin>|<slim>" → texture, for skins whose image has been hashed this run. */
    private val resolved = ConcurrentHashMap<String, Texture>()
    private val failed = ConcurrentHashMap<String, String>()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
    @Volatile private var queue: ExecutorService = newQueue()

    private fun newQueue(): ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FemMobs-Skins").apply { isDaemon = true }
    }

    private fun key(skin: String, slim: Boolean) = "$skin|$slim"

    /** Re-reads the cache and forgets failures (so /femmobs reload retries them). */
    fun load() {
        folder.mkdirs()
        byHash.clear(); resolved.clear(); failed.clear()
        val yaml = YamlConfiguration.loadConfiguration(cacheFile)
        for (k in yaml.getKeys(false)) {
            val s = yaml.getConfigurationSection(k) ?: continue
            val value = s.getString("value") ?: continue
            byHash[k] = Texture(value, s.getString("signature"))
        }
    }

    /**
     * Resolves already-uploaded image skins right away (reads and hashes the files), so NPCs spawn with their skin
     * instead of the default one followed by a respawn. Images never uploaded are left to [texture].
     */
    fun preload(skins: Collection<Pair<String, Boolean>>) {
        for ((skin, slim) in skins.distinct()) {
            if (!isImage(skin)) continue
            runCatching {
                val hash = sha256(source(skin))
                byHash["$hash:${variant(slim)}"]?.let { resolved[key(skin, slim)] = it }
            }
        }
    }

    fun shutdown() { queue.shutdownNow() }

    /** True for skins that come from an image: `name.png`, `file:name.png`, or an http(s) URL. */
    fun isImage(skin: String): Boolean {
        val s = skin.lowercase()
        return s.startsWith("file:") || s.startsWith("http://") || s.startsWith("https://") || s.endsWith(".png")
    }

    /** The texture for an image skin, or null while it's being uploaded (or failed). Any thread. */
    fun texture(skin: String, slim: Boolean): Texture? {
        val k = key(skin, slim)
        resolved[k]?.let { return it }
        if (!failed.containsKey(k) && pending.add(k)) queue.execute { resolve(skin, slim) }
        return null
    }

    /** The skin of the player called [name], or null while it's being looked up (or there's none). Any thread. */
    fun ofPlayer(name: String, slim: Boolean): Texture? {
        val k = key(name, slim)
        resolved[k]?.let { return it }
        if (!failed.containsKey(k) && pending.add(k)) queue.execute {
            try {
                val profile = org.bukkit.Bukkit.createProfile(name)
                profile.complete(true)
                val property = profile.properties.firstOrNull { it.name == "textures" } ?: error("no such player")
                resolved[k] = Texture(property.value, property.signature)
                onReady(name, slim)
            } catch (e: Exception) {
                failed[k] = e.message ?: e.javaClass.simpleName
                plugin.logger.warning("The skin of player '$name' couldn't be loaded: ${e.message}. NPCs wearing it use the default skin; /femmobs reload retries.")
            } finally { pending.remove(k) }
        }
        return null
    }

    /** "ready", "uploading", "failed: ...", for /npc skins. */
    fun status(skin: String, slim: Boolean): String {
        val k = key(skin, slim)
        return when {
            resolved.containsKey(k) -> "ready"
            k in pending -> "uploading"
            failed[k] != null -> "failed: ${failed[k]}"
            else -> "uploads when an NPC wearing it is placed"
        }
    }

    /** Images in the skins folder, for tab completion and the skin list. */
    fun files(): List<String> = folder.listFiles { f -> f.isFile && f.name.lowercase().endsWith(".png") }
        ?.map { it.name }?.sorted() ?: emptyList()

    private fun file(skin: String) = File(folder, skin.removePrefix("file:").trim())

    /** The image bytes for a file skin, or the URL's bytes (as text) for a URL skin, which MineSkin downloads itself. */
    private fun source(skin: String): ByteArray =
        if (skin.startsWith("http", ignoreCase = true)) skin.toByteArray()
        else file(skin).takeIf { it.isFile }?.readBytes() ?: error("no file ${file(skin).name} in plugins/FemMobs/skins/")

    private fun variant(slim: Boolean) = if (slim) "slim" else "classic"

    private fun resolve(skin: String, slim: Boolean) {
        val k = key(skin, slim)
        try {
            val data = source(skin)
            val cacheKey = "${sha256(data)}:${variant(slim)}"
            val texture = byHash[cacheKey] ?: run {
                val uploaded = upload(skin, data, slim)
                byHash[cacheKey] = uploaded
                saveCache()
                plugin.logger.info("Skin '$skin' uploaded to MineSkin and cached.")
                uploaded
            }
            resolved[k] = texture
            failed.remove(k)
            onReady(skin, slim)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            failed[k] = e.message ?: e.javaClass.simpleName
            plugin.logger.warning("Skin '$skin' couldn't be loaded: ${e.message}. NPCs wearing it use the default skin; /femmobs reload retries.")
        } finally {
            pending.remove(k)
        }
    }

    private fun upload(skin: String, data: ByteArray, slim: Boolean): Texture {
        val name = skin.substringAfterLast('/').removePrefix("file:").substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9_-]"), "_").take(20)
        repeat(6) { attempt ->
            val builder = HttpRequest.newBuilder(URI.create("https://api.mineskin.org/v2/generate"))
                .timeout(Duration.ofSeconds(90))
                .header("User-Agent", "FemMobs/${plugin.pluginMeta.version}")
                .header("Accept", "application/json")
            plugin.config.getString("npcs.mineskin-api-key")?.takeIf { it.isNotBlank() }
                ?.let { builder.header("Authorization", "Bearer $it") }
            val request = if (skin.startsWith("http", ignoreCase = true)) {
                val body = JsonObject().apply {
                    addProperty("url", skin); addProperty("variant", variant(slim))
                    addProperty("visibility", "unlisted"); addProperty("name", name)
                }
                builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
            } else {
                val boundary = "----FemMobs" + UUID.randomUUID().toString().replace("-", "")
                builder.header("Content-Type", "multipart/form-data; boundary=$boundary")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(multipart(boundary, data, mapOf(
                        "variant" to variant(slim), "visibility" to "unlisted", "name" to name,
                    )))).build()
            }
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            val json = runCatching { JsonParser.parseString(response.body()).asJsonObject }.getOrNull()
            if (response.statusCode() == 200 && json != null) {
                val textureData = json.getAsJsonObject("skin")?.getAsJsonObject("texture")?.getAsJsonObject("data")
                    ?: error("MineSkin answered without a texture")
                return Texture(textureData.get("value").asString, textureData.get("signature")?.takeIf { !it.isJsonNull }?.asString)
            }
            if (response.statusCode() == 429 || response.statusCode() >= 500) {
                val waitMs = response.headers().firstValue("Retry-After").map { it.toLongOrNull()?.times(1000) }.orElse(null)
                    ?: runCatching { json!!.getAsJsonObject("rateLimit").getAsJsonObject("next").get("relative").asLong }.getOrNull()
                    ?: (10_000L * (attempt + 1))
                plugin.logger.fine("MineSkin busy (${response.statusCode()}), retrying '$skin' in ${waitMs / 1000}s")
                Thread.sleep(waitMs.coerceIn(1_000, 120_000))
                return@repeat
            }
            val message = runCatching { json!!.getAsJsonArray("errors")[0].asJsonObject.get("message").asString }.getOrNull()
                ?: response.body().take(200)
            error("MineSkin ${response.statusCode()}: $message")
        }
        error("MineSkin kept rate-limiting; try again later")
    }

    private fun multipart(boundary: String, file: ByteArray, fields: Map<String, String>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray())
        for ((k, v) in fields) w("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
        w("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"skin.png\"\r\nContent-Type: image/png\r\n\r\n")
        out.write(file)
        w("\r\n--$boundary--\r\n")
        return out.toByteArray()
    }

    private fun saveCache() {
        val yaml = YamlConfiguration()
        yaml.options().setHeader(listOf("Skin textures from MineSkin, by image SHA-256 and arm model. Safe to delete: images are uploaded again."))
        byHash.toSortedMap().forEach { (k, t) -> yaml.set("$k.value", t.value); yaml.set("$k.signature", t.signature) }
        synchronized(this) {
            runCatching { cacheFile.writeText(yaml.saveToString()) }.onFailure { plugin.logger.log(Level.WARNING, "Could not save skin-cache.yml", it) }
        }
    }

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    companion object {
        /** Images bundled in the jar, copied to plugins/FemMobs/skins/ when missing. None: a server brings its own. */
        val BUNDLED = emptyList<String>()
    }
}
