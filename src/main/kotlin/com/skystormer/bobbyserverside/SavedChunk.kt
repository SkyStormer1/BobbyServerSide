package com.skystormer.bobbyserverside

import net.minecraft.SharedConstants
import net.minecraft.core.Holder
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.Tag
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.PalettedContainerFactory

/** Where a chunk Bobby has came from, the least worth keeping first. */
enum class Origin {
    NOTHING,

    /** Rebuilt from BlueMap by Sky's Map Exposer. */
    BLUEMAP,

    /** Sent by the server. */
    SERVER,

    /** Sent by the server over a chunk you saw yourself, with what the server hides kept. */
    SERVER_OVER_SEEN,

    /** You were there. */
    SEEN,

    /** Yours, saved by another version of the game: what is in it cannot be told, so it is not touched. */
    SEEN_OTHER_VERSION,
    ;

    val hasSeenGround: Boolean get() = this >= SERVER_OVER_SEEN
}

/** What Bobby has of a chunk, and the second it is from (0: unknown, or not to be trusted as real). */
data class Held(val origin: Origin, val time: Long) {
    companion object {
        val NOTHING = Held(Origin.NOTHING, 0L)
    }
}

/** Chunks in the form Bobby saves them, which is the game's own. The note of where one came from is inside it. */
class SavedChunk(private val factory: PalettedContainerFactory, private val minSection: Int, private val sectionCount: Int) {

    fun write(pos: ChunkPos, sections: Array<Section>, time: Long, overSeen: Boolean, blockEntities: ListTag = ListTag()): CompoundTag {
        val root = CompoundTag()
        root.putInt("DataVersion", dataVersion())
        root.putInt("xPos", pos.x())
        root.putInt("yPos", minSection)
        root.putInt("zPos", pos.z())
        root.putBoolean("isLightOn", true)
        root.putString("Status", "full")
        root.putLong(TIME, time)
        if (overSeen) root.putBoolean(OVER_SEEN, true)
        val blockCodec = factory.blockStatesContainerCodec()
        val biomeCodec = factory.biomeContainerCodec()
        val list = ListTag()
        for (section in sections) {
            val tag = CompoundTag()
            tag.putByte("Y", section.y.toByte())
            tag.put("block_states", blockCodec.encodeStart(NbtOps.INSTANCE, section.blocks.states).getOrThrow())
            tag.put("biomes", biomeCodec.encodeStart(NbtOps.INSTANCE, section.blocks.biomes).getOrThrow())
            section.blockLight?.takeIf { !it.isEmpty }?.let { tag.putByteArray("BlockLight", it.data) }
            section.skyLight?.takeIf { !it.isEmpty }?.let { tag.putByteArray("SkyLight", it.data) }
            list.add(tag)
        }
        // Open sky over the top of the world.
        val above = CompoundTag()
        above.putByte("Y", (minSection + sectionCount).toByte())
        above.putByteArray("SkyLight", ByteArray(2048) { -1 })
        list.add(above)
        root.put("sections", list)
        root.put("block_entities", blockEntities)
        return root
    }

    /** Every section of [saved] from the bottom, or null when it cannot be read as this game version's. */
    fun read(saved: CompoundTag): Array<Section>? {
        if (saved.getIntOr("DataVersion", 0) != dataVersion()) return null
        val found = arrayOfNulls<Section>(sectionCount)
        val blockCodec = factory.blockStatesContainerCodec()
        for (tag in saved.getListOrEmpty("sections").filterIsInstance<CompoundTag>()) {
            val i = tag.getByteOr("Y", 0).toInt() - minSection
            if (i !in 0 until sectionCount) continue
            val states = tag.get("block_states") ?: continue
            val blocks = blockCodec.parse(NbtOps.INSTANCE, states).result().orElse(null) as? PalettedContainer ?: return null
            // Only its blocks are looked at, unless the whole section is kept: then as it was saved.
            found[i] = Section(minSection + i, LevelChunkSection(blocks, biomes(tag) ?: return null).also { it.recalcBlockCounts() }, light(tag, "BlockLight"), light(tag, "SkyLight"))
        }
        return Array(sectionCount) { found[it] ?: Section(minSection + it, LevelChunkSection(factory), null, null) }
    }

    private fun biomes(section: CompoundTag): PalettedContainer<Holder<Biome>>? {
        val saved = section.get("biomes") ?: return factory.createForBiomes()
        return factory.biomeContainerCodec().parse(NbtOps.INSTANCE, saved).result().orElse(null) as? PalettedContainer
    }

    private fun light(section: CompoundTag, name: String): DataLayer? =
        section.getByteArray(name).orElse(null)?.takeIf { it.size == 2048 }?.let(::DataLayer)

    companion object {
        private const val TIME = "bobbyserverside_time"
        private const val OVER_SEEN = "bobbyserverside_over_seen"
        private const val MAP_EXPOSER = "skysmapexposer_bluemap"

        private fun isOthers(saved: CompoundTag) = saved.getIntOr("DataVersion", 0) != dataVersion()

        private fun dataVersion() = SharedConstants.getCurrentVersion().dataVersion().version()

        fun held(saved: CompoundTag?): Held = when {
            saved == null -> Held.NOTHING
            isOthers(saved) && (saved.getBooleanOr(OVER_SEEN, false) || (TIME !in saved && !saved.getBooleanOr(MAP_EXPOSER, false))) -> Held(Origin.SEEN_OTHER_VERSION, 0L)
            // Bobby cannot show it, so it is had again whole, whatever its time.
            isOthers(saved) && TIME in saved -> Held(Origin.SERVER, 0L)
            saved.getBooleanOr(OVER_SEEN, false) -> Held(Origin.SERVER_OVER_SEEN, saved.getLongOr(TIME, 0L))
            saved.getLongOr(TIME, 0L) != 0L -> Held(Origin.SERVER, saved.getLongOr(TIME, 0L))
            saved.getBooleanOr(MAP_EXPOSER, false) -> Held(Origin.BLUEMAP, 0L)
            // Bobby notes the millisecond it saved a chunk. Counted a minute early, as clocks differ.
            else -> Held(Origin.SEEN, (saved.getLongOr("age", 0L) / 1000L - 60L).coerceAtLeast(0L))
        }

        /** What is in chests, on signs and so on, where the block it belongs to is still there. */
        fun blockEntitiesStillThere(saved: CompoundTag, old: Array<Section>, now: Array<Section>, minSection: Int): ListTag {
            val kept = ListTag()
            for (tag: Tag in saved.getListOrEmpty("block_entities")) {
                if (tag !is CompoundTag) continue
                val y = tag.getIntOr("y", Int.MIN_VALUE)
                val i = (y shr 4) - minSection
                if (i !in now.indices) continue
                val x = tag.getIntOr("x", 0) and 15
                val z = tag.getIntOr("z", 0) and 15
                if (old[i].blocks.getBlockState(x, y and 15, z).block == now[i].blocks.getBlockState(x, y and 15, z).block) kept.add(tag.copy())
            }
            return kept
        }
    }
}
