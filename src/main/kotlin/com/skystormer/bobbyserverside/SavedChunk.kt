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

/** Where a chunk in Bobby came from. Goes from least important to keep to most important. */
enum class Origin {
    NOTHING,

    /** Made from BlueMap by Sky's Map Exposer. Only happens if you use that mod too. This mod doesn't need it. */
    BLUEMAP,

    /** Sent by the server. */
    SERVER,

    /** Sent by the server for a chunk you had explored. The blocks the server hides were kept from your copy. */
    SERVER_OVER_SEEN,

    /** You explored it yourself. */
    SEEN,

    /** You explored it in another Minecraft version. I can't read it, so I don't touch it. */
    SEEN_OTHER_VERSION,
    ;

    val hasSeenGround: Boolean get() = this >= SERVER_OVER_SEEN
}

/** What Bobby has for a chunk, and its time in seconds. 0 means the time is unknown or the chunk isn't the real thing. */
data class Held(val origin: Origin, val time: Long) {
    companion object {
        val NOTHING = Held(Origin.NOTHING, 0L)
    }
}

/**
 * File translation, part 2. This takes the sections from [ChunkReader] and turns them into the format Bobby saves. It can also
 * go the other way and read a chunk Bobby already saved.
 *
 * Bobby saves chunks the same way Minecraft saves worlds: region files (`r.0.0.mca`) with one NBT tag per chunk. So I just make
 * the same tag Minecraft would, and Bobby treats it like a chunk it saved itself. What's in the tag:
 * - `DataVersion`: the Minecraft version that saved it. Bobby won't load chunks from another version until you upgrade them;
 * - `sections`: blocks, biomes and light. I use Minecraft's own code to write these so the format is always right;
 * - `block_entities`: chests, signs and so on. The server never sends these, so if there are any, they're yours ([blockEntitiesStillThere]);
 * - my own notes, `bobbyserverside_time` and `bobbyserverside_over_seen`. Minecraft and Bobby just ignore them.
 *
 * The notes are how I know if a chunk came from the server or if you actually explored it. I keep them inside the chunk instead
 * of in a separate file so they can't get mixed up. Delete Bobby's folder and the notes are gone too.
 */
class SavedChunk(private val factory: PalettedContainerFactory, private val minSection: Int, private val sectionCount: Int) {

    fun write(pos: ChunkPos, sections: Array<Section>, time: Long, overSeen: Boolean, blockEntities: ListTag = ListTag()): CompoundTag {
        val root = CompoundTag()
        root.putInt("DataVersion", dataVersion())
        root.putInt("xPos", pos.x())
        root.putInt("yPos", minSection)
        root.putInt("zPos", pos.z())
        root.putBoolean("isLightOn", true)
        root.putString("Status", "full")
        // My note: how old the server's copy is. If this is here, the chunk came from the server.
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
        // Daylight above the top of the world.
        val above = CompoundTag()
        above.putByte("Y", (minSection + sectionCount).toByte())
        above.putByteArray("SkyLight", ByteArray(2048) { -1 })
        list.add(above)
        root.put("sections", list)
        root.put("block_entities", blockEntities)
        return root
    }

    /**
     * Goes the other way: reads a chunk Bobby saved so I can compare it with what the server sent. Returns null if it can't be read,
     * like when it's from another Minecraft version. If that happens, leave the chunk alone! "Can't read it" doesn't mean "nothing there".
     */
    fun read(saved: CompoundTag): Array<Section>? {
        if (saved.getIntOr("DataVersion", 0) != dataVersion()) return null
        val found = arrayOfNulls<Section>(sectionCount)
        val blockCodec = factory.blockStatesContainerCodec()
        for (tag in saved.getListOrEmpty("sections").filterIsInstance<CompoundTag>()) {
            val i = tag.getByteOr("Y", 0).toInt() - minSection
            if (i !in 0 until sectionCount) continue
            val states = tag.get("block_states") ?: continue
            val blocks = blockCodec.parse(NbtOps.INSTANCE, states).result().orElse(null) as? PalettedContainer ?: return null
            // Usually only the blocks are used. If the whole section is kept, its biomes and light are needed too.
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

        /**
         * Checks the notes to see where a chunk came from. No note? Then I assume you explored it.
         * I'd rather keep a chunk I didn't need to than replace land you actually went to.
         */
        fun held(saved: CompoundTag?): Held = when {
            saved == null -> Held.NOTHING
            isOthers(saved) && (saved.getBooleanOr(OVER_SEEN, false) || (TIME !in saved && !saved.getBooleanOr(MAP_EXPOSER, false))) -> Held(Origin.SEEN_OTHER_VERSION, 0L)
            // Bobby can't show it, so download it again no matter how new it is.
            isOthers(saved) && TIME in saved -> Held(Origin.SERVER, 0L)
            saved.getBooleanOr(OVER_SEEN, false) -> Held(Origin.SERVER_OVER_SEEN, saved.getLongOr(TIME, 0L))
            saved.getLongOr(TIME, 0L) != 0L -> Held(Origin.SERVER, saved.getLongOr(TIME, 0L))
            saved.getBooleanOr(MAP_EXPOSER, false) -> Held(Origin.BLUEMAP, 0L)
            // Bobby stores when it saved a chunk. I count it as a minute older, since your clock and the server's might not match.
            else -> Held(Origin.SEEN, (saved.getLongOr("age", 0L) / 1000L - 60L).coerceAtLeast(0L))
        }

        /** Keeps the data of chests, signs and so on, but only if that block is still there. */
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
