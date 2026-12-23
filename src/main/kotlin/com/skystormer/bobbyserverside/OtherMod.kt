package com.skystormer.bobbyserverside

import dev.vox.lss.api.LSSApi
import dev.vox.lss.api.VoxelColumnConsumer
import dev.vox.lss.api.VoxelColumnData
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level

/**
 * Used when LOD Server Support (Voxy Server Side) is also installed on the client. That mod asks the server for chunks and
 * shares each one with other mods. It never asks for a chunk twice, so chunks it got before this mod was installed only come
 * again after its `/lss reset` command.
 */
object OtherMod {
    private const val STOP = 6144
    private const val SECTION_BYTES = 8192L

    fun listen() = LSSApi.registerColumnConsumer(object : VoxelColumnConsumer {
        override fun onVoxelColumnReceived(level: ClientLevel, dimension: ResourceKey<Level>, chunkX: Int, chunkZ: Int, column: VoxelColumnData) {
            if (!Settings.current.enabled) return
            // It thinks a chunk was delivered unless I say otherwise, and then never sends it again.
            val handle = LSSApi.captureIngestFailureHandle()
            val release = handle?.deferAcceptance()
            val done: (Boolean) -> Unit = { saved ->
                if (!saved) handle?.report()
                release?.run()
            }
            // Make a copy, because every mod gets the same objects.
            val sent = column.sections().map { Section(it.sectionY(), it.section().copy(), it.blockLight(), it.skyLight()) }
            Minecraft.getInstance().execute {
                val land = BobbyServerSide.land?.takeIf { it.level === level } ?: return@execute done(false)
                land.accept(chunkX, chunkZ, column.columnTimestamp(), sent.size * SECTION_BYTES, done) { land.complete(sent) }
            }
        }

        // Counted in sections. That mod slows down as this number grows, and stops at 6144.
        override fun pendingIngestBacklog(): Int =
            if (MemoryGuard.game.level == MemoryGuard.Level.LOW) STOP else BobbyServerSide.land?.let { it.inWork * it.level.sectionsCount } ?: 0
    })
}
