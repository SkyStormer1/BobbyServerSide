package com.skystormer.bobbyserverside

import dev.vox.lss.api.LSSApi
import dev.vox.lss.api.VoxelColumnConsumer
import dev.vox.lss.api.VoxelColumnData
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level

/**
 * With LOD Server Support (Voxy Server Side) on this side too, it asks the server, and gives each chunk to everyone who
 * signs up. It asks for none twice: what it got before this mod was there comes only after its `/lss reset`.
 */
object OtherMod {
    private const val STOP = 6144
    private const val SECTION_BYTES = 8192L

    fun listen() = LSSApi.registerColumnConsumer(object : VoxelColumnConsumer {
        override fun onVoxelColumnReceived(level: ClientLevel, dimension: ResourceKey<Level>, chunkX: Int, chunkZ: Int, column: VoxelColumnData) {
            if (!Settings.current.enabled) return
            // It takes a chunk as delivered unless told otherwise, and never sends it again then.
            val handle = LSSApi.captureIngestFailureHandle()
            val release = handle?.deferAcceptance()
            val done: (Boolean) -> Unit = { saved ->
                if (!saved) handle?.report()
                release?.run()
            }
            // Copied, as every mod is given the same ones.
            val sent = column.sections().map { Section(it.sectionY(), it.section().copy(), it.blockLight(), it.skyLight()) }
            Minecraft.getInstance().execute {
                val land = BobbyServerSide.land?.takeIf { it.level === level } ?: return@execute done(false)
                land.accept(chunkX, chunkZ, column.columnTimestamp(), sent.size * SECTION_BYTES, done) { land.complete(sent) }
            }
        }

        // In sections; it slows down as this grows and stops at 6144.
        override fun pendingIngestBacklog(): Int =
            if (MemoryGuard.game.level == MemoryGuard.Level.LOW) STOP else BobbyServerSide.land?.let { it.inWork * it.level.sectionsCount } ?: 0
    })
}
