package com.skystormer.bobbyserverside

import de.johni0702.minecraft.bobby.ext.ClientChunkCacheExt
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.minecraft.client.Minecraft
import net.minecraft.client.Screenshot
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.core.BlockPos
import net.minecraft.world.level.ChunkPos
import java.nio.file.Files
import java.nio.file.Path

/** For testing: does what each line added to a file says, and says in the log every second how far it is. Not in the jar. */
object TestDriver {
    private val file = Path.of(System.getProperty("bobbyserverside.test"))
    private var done = 0
    private var ticks = 0
    private var last = ""
    private val eaten = ArrayList<ByteArray>()

    @JvmStatic
    fun start() = ClientTickEvents.END_CLIENT_TICK.register { client ->
        if (client.gui.screen() is PauseScreen) client.gui.setScreen(null)
        if (++ticks % 5 == 0) {
            val lines = if (Files.exists(file)) Files.readAllLines(file) else emptyList()
            while (done < lines.size) run(client, lines[done++].trim())
        }
        if (ticks % 20 == 0) progress(client)
    }

    private fun progress(client: Minecraft) {
        val land = BobbyServerSide.land ?: return
        val now = "got ${land.received} (${land.receivedBytes.get() / 1024} KB) saved ${land.saved} merged ${land.merged} kept ${land.kept} failed ${land.failed} inWork ${land.inWork} " +
            "toShow ${land.yetToShow} waiting ${land.wanted.waitingFor} settled ${land.wanted.done} leftOut ${land.leftOut} mem ${MemoryGuard.game.level} most ${land.mostWaitingBytes.get() / 1024} KB work ${land.workNanos.get() / 1_000_000} ms remembered ${land.wanted.remembered} longest show ${land.longestShow / 1000} us fps ${client.fps} heap ${Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) shr 20 }}/${Runtime.getRuntime().maxMemory() shr 20}"
        if (now.substringBefore(" remembered") != last) Log.info("TEST {}", now)
        land.longestShow = 0L
        last = now.substringBefore(" remembered")
    }

    private fun run(client: Minecraft, line: String) {
        val rest = line.substringAfter(' ', "")
        Log.info("TEST > {}", line)
        when (line.substringBefore(' ')) {
            "status" -> Commands.status().forEach { Log.info("TEST status: {}", it) }
            "command" -> client.player?.connection?.sendCommand(rest)
            "client" -> client.player?.connection?.let { net.fabricmc.fabric.api.client.command.v2.ClientCommands.getActiveDispatcher()?.execute(rest, it.suggestionsProvider as net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource) }
            "screenshot" -> Screenshot.grab(client, false)
            "block" -> {
                val (x, y, z) = rest.split(' ').map(String::toInt)
                val bobby = (client.level?.chunkSource as? ClientChunkCacheExt)?.bobby_getFakeChunkManager() ?: return Log.warn("TEST no Bobby")
                val saved = bobby.storage.loadTag(ChunkPos(x shr 4, z shr 4)).get().orElse(null)
                Log.info("TEST block {}: shown {}, saved chunk {}", rest, bobby.getChunk(x shr 4, z shr 4)?.getBlockState(BlockPos(x, y, z)), saved?.let(SavedChunk::held))
            }
            // Takes up this many MB, or lets go of all of it with 0.
            "eat" -> if (rest == "0") eaten.clear() else repeat(rest.toInt() * 4) { eaten.add(ByteArray(1 shl 18)) }
            // Makes a saved chunk look like one you visited in another version of the game; and how it is in the file.
            "old", "raw" -> {
                val (x, z) = rest.split(' ').map(String::toInt)
                val storage = (client.level?.chunkSource as? ClientChunkCacheExt)?.bobby_getFakeChunkManager()?.storage ?: return
                val tag = storage.read(ChunkPos(x, z)).get().orElse(null)
                if (line.startsWith("old")) storage.save(ChunkPos(x, z), tag!!.copy().apply { putInt("DataVersion", 1); remove("bobbyserverside_time") })
                Log.info("TEST {} {}: version {} time {} {}", line.substringBefore(' '), rest, tag?.getIntOr("DataVersion", 0), tag?.getLongOr("bobbyserverside_time", 0L), SavedChunk.held(tag))
            }
            "off", "on" -> BobbyServerSide.switch(line == "on")
            "quit" -> client.stop()
        }
    }
}
