package com.skystormer.bobbyserverside

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection

/**
 * This protects the underground in chunks you've been to, because that's where the important stuff is.
 *
 * The server sends the real chunk, but it can hide blocks. To stop people from X-raying, it swaps ores, chests and whatever else
 * the owner picked for the most common block around it. If you already saw one of those blocks, I keep yours. If it was actually
 * mined, the server sends air, so I use the air. Sky's Map Exposer does the same thing for Voxy (`ServerSideChunks`).
 *
 * Example: you found diamonds, and the server hides ores.
 *
 * | You saw | The server sends | What I keep | Why |
 * |---|---|---|---|
 * | diamond ore | deepslate (the most common block there) | diamond ore | the server is hiding it |
 * | diamond ore | air | air | someone mined it |
 * | stone | dirt | dirt | nobody hides stone, so it really changed |
 * | a chest on the surface | grass | grass | only underground blocks get hidden |
 *
 * This is only for chunks you've been to. Everywhere else there's nothing of yours to protect, so I just use the server's chunk.
 */
object KeepSeen {

    /** Returns [sent], but with your blocks from [old] put back where the server seems to hide them. Both lists start at the bottom of the world. */
    fun merge(sent: Array<Section>, old: Array<Section>): Array<Section> {
        // The highest block in each column. Anyone can see that block, so the server has no reason to hide it.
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
            // The whole section is one block, it's underground, and yours had more in it. The server is hiding it, so I keep yours.
            if (counts.size == 1 && s < topSection && hidesAll(counts.keys.first(), mine)) return@Array mine
            // The block the server would use to cover up hidden ones: the most common block in this section.
            val filler = counts.reference2IntEntrySet().filter { !it.key.isAir }.maxByOrNull { it.intValue }?.key ?: return@Array now
            var changed: LevelChunkSection? = null
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                if (s * 16 + y >= tops[z * 16 + x] || now.blocks.getBlockState(x, y, z) !== filler) continue
                val own = mine.blocks.getBlockState(x, y, z)
                // You had air, the same block or plain ground here, so nothing is being hidden. I use the server's block.
                if (own.isAir || own.block == filler.block || own.block in ORDINARY) continue
                // Only make a copy when something has to change. Most sections don't need one.
                (changed ?: now.blocks.copy().also { changed = it }).setBlockState(x, y, z, own, false)
            }
            changed?.let { Section(now.y, it, now.blockLight, now.skyLight) } ?: now
        }
    }

    /**
     * The server sent a whole section as one block ([only]), and there's more ground above it. Is it hiding something? If yours has
     * more than one kind of block there, then yes. If the server sent only air, yours also has to be mostly solid.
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

    /** Plain ground. Nobody hides these, so if one of them changed, the change is real. */
    private val ORDINARY: Set<Block> = setOf(
        Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.DEEPSLATE, Blocks.TUFF, Blocks.CALCITE,
        Blocks.DRIPSTONE_BLOCK, Blocks.SMOOTH_BASALT, Blocks.BEDROCK, Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.ROOTED_DIRT,
        Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.MYCELIUM, Blocks.MUD, Blocks.GRAVEL, Blocks.SAND, Blocks.RED_SAND,
        Blocks.SANDSTONE, Blocks.RED_SANDSTONE, Blocks.TERRACOTTA, Blocks.SNOW_BLOCK, Blocks.ICE, Blocks.PACKED_ICE,
        Blocks.WATER, Blocks.LAVA, Blocks.NETHERRACK, Blocks.BASALT, Blocks.BLACKSTONE, Blocks.SOUL_SAND, Blocks.SOUL_SOIL,
        Blocks.MAGMA_BLOCK, Blocks.END_STONE,
    )
}
