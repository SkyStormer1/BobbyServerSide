package com.skystormer.bobbyserverside

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection

/**
 * What the server sends is the real chunk, but it may hide blocks: it puts the most common block around in
 * place of ores, chests or whatever its owner lists. Where you saw one of those, yours is kept, and so are
 * whole sections sent as one single block. A block that was mined comes as air, not as hidden, and is taken.
 * The same rules as Sky's Map Exposer has for Voxy (`ServerSideChunks`).
 */
object KeepSeen {

    /** [sent] with yours from [old] put back where the server seems to hide it. Both from the bottom of the world up. */
    fun merge(sent: Array<Section>, old: Array<Section>): Array<Section> {
        val tops = IntArray(256) { -1 }
        for ((s, section) in sent.withIndex()) {
            if (section.blocks.hasOnlyAir()) continue
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                if (!section.blocks.getBlockState(x, y, z).isAir) tops[z * 16 + x] = maxOf(tops[z * 16 + x], s * 16 + y)
            }
        }
        val topSection = Math.floorDiv(tops.max(), 16)
        return Array(sent.size) { s ->
            val now = sent[s]
            val mine = old[s]
            val counts = Reference2IntOpenHashMap<BlockState>()
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) counts.addTo(now.blocks.getBlockState(x, y, z), 1)
            if (counts.size == 1 && s < topSection && hidesAll(counts.keys.first(), mine)) return@Array mine
            val filler = counts.reference2IntEntrySet().filter { !it.key.isAir }.maxByOrNull { it.intValue }?.key ?: return@Array now
            var changed: LevelChunkSection? = null
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                if (s * 16 + y >= tops[z * 16 + x] || now.blocks.getBlockState(x, y, z) !== filler) continue
                val own = mine.blocks.getBlockState(x, y, z)
                if (own.isAir || own.block == filler.block || own.block in ORDINARY) continue
                (changed ?: now.blocks.copy().also { changed = it }).setBlockState(x, y, z, own, false)
            }
            changed?.let { Section(now.y, it, now.blockLight, now.skyLight) } ?: now
        }
    }

    /**
     * Whether a section sent as [only] throughout, with more ground above it, stands for ground the server does
     * not show: yours has more than one block there and, for air, is mostly solid.
     */
    private fun hidesAll(only: BlockState, mine: Section): Boolean {
        val first = mine.blocks.getBlockState(0, 0, 0)
        var solid = 0
        var varied = false
        for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
            val own = mine.blocks.getBlockState(x, y, z)
            if (!own.isAir) solid++
            if (own !== first) varied = true
        }
        return if (only.isAir) solid > 16 * 16 * 8 else varied
    }

    /** Plain ground: nobody hides it, so another block in its place is a real change. */
    private val ORDINARY: Set<Block> = setOf(
        Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.DEEPSLATE, Blocks.TUFF, Blocks.CALCITE,
        Blocks.DRIPSTONE_BLOCK, Blocks.SMOOTH_BASALT, Blocks.BEDROCK, Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.ROOTED_DIRT,
        Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.MYCELIUM, Blocks.MUD, Blocks.GRAVEL, Blocks.SAND, Blocks.RED_SAND,
        Blocks.SANDSTONE, Blocks.RED_SANDSTONE, Blocks.TERRACOTTA, Blocks.SNOW_BLOCK, Blocks.ICE, Blocks.PACKED_ICE,
        Blocks.WATER, Blocks.LAVA, Blocks.NETHERRACK, Blocks.BASALT, Blocks.BLACKSTONE, Blocks.SOUL_SAND, Blocks.SOUL_SOIL,
        Blocks.MAGMA_BLOCK, Blocks.END_STONE,
    )
}
