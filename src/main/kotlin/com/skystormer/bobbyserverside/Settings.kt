package com.skystormer.bobbyserverside

import com.google.gson.GsonBuilder
import net.fabricmc.loader.api.FabricLoader
import java.nio.file.Files

/** The settings, saved in `config/bobbyserverside.json`. */
class Settings {
    var enabled = true

    /** How many chunks around you to ask for. 0 means your render distance, which is as far as Bobby shows. */
    var distance = 0

    /** Whether a newer copy from the server may update chunks you explored. */
    var updateSeen = true

    fun save() {
        runCatching { Files.writeString(FILE, GSON.toJson(this)) }.onFailure { Log.warn("Could not save the settings: {}", it.toString()) }
    }

    companion object {
        const val MAX_DISTANCE = 128
        private val GSON = GsonBuilder().setPrettyPrinting().create()
        private val FILE = FabricLoader.getInstance().configDir.resolve("bobbyserverside.json")

        val current: Settings by lazy {
            val read = runCatching { if (Files.exists(FILE)) GSON.fromJson(Files.readString(FILE), Settings::class.java) else null }
                .onFailure { Log.warn("Could not read the settings, so they are the usual ones: {}", it.toString()) }.getOrNull()
            (read ?: Settings()).also { it.distance = it.distance.coerceIn(0, MAX_DISTANCE) }
        }
    }
}
