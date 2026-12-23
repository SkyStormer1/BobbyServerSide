package com.skystormer.bobbyserverside

import com.skystormer.bobbyserverside.lss.ClientSkyLightEstimator
import com.skystormer.bobbyserverside.lss.IdentityCodec
import com.skystormer.bobbyserverside.lss.WireSectionCursor
import net.minecraft.core.Holder
import net.minecraft.core.Registry
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.Property
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * File translation, part 1. This takes what the server sends and turns it into normal Minecraft chunk sections.
 * Part 2 is [SavedChunk], which turns those into files Bobby can use. Safe to run on any thread.
 *
 * How the message works: first there's one big list of names for the whole chunk (`minecraft:oak_stairs[facing=east]`,
 * `minecraft:plains`). Then come the sections, 16 blocks tall each. Repeating the names every time would waste space, so each
 * section has its own small list (a palette) that points to the big list, and every block is just a number in that palette.
 *
 * Why names and not block IDs? Because the IDs change between Minecraft versions. With names, it doesn't matter if the server
 * is on a different version than you.
 */
class ChunkReader(
    private val factory: PalettedContainerFactory,
    private val biomes: Registry<Biome>,
    private val minSection: Int,
    private val sectionCount: Int,
    private val hasSky: Boolean,
) {
    private val states = ConcurrentHashMap<String, BlockState>()
    private val biomesByName = ConcurrentHashMap<String, Holder<Biome>>()
    private val plains: Holder<Biome> by lazy {
        biomes.get(Identifier.parse("minecraft:plains")).orElse(null) ?: biomes.listElements().findFirst().orElseThrow()
    }

    /** Returns every section from the bottom of the world to the top. Sections the server didn't send are air. */
    fun read(body: ByteArray): Array<Section> {
        val column = WireSectionCursor.parse(body, WireSectionCursor.Layout.V20)
        val names = column.dictionary()
        return complete(column.sections().map { sent ->
            // Everything starts as air, so I can skip air blocks below.
            val blocks = factory.createForBlockStates()
            val palette = sent.blocks().palette()!!.map { state(names[it]) }
            // 0 bits per block means the whole section is the same block.
            if (sent.blocks().bits() == 0) {
                val only = palette[0]
                if (!only.isAir) each { x, y, z, _ -> blocks.getAndSetUnchecked(x, y, z, only) }
            } else {
                val cells = WireSectionCursor.unpack(sent.blocks().data(), sent.blocks().bits(), 4096)
                each { x, y, z, i -> palette[cells[i]].let { if (!it.isAir) blocks.getAndSetUnchecked(x, y, z, it) } }
            }
            // Minecraft stores one biome for every 4 x 4 x 4 blocks, so a section has 64 of them.
            val biomeContainer = factory.createForBiomes()
            val biomePalette = sent.biomes().palette()!!.map { biome(names[it]) }
            val biomeCells = if (sent.biomes().bits() == 0) IntArray(64) else WireSectionCursor.unpack(sent.biomes().data(), sent.biomes().bits(), 64)
            //? if >=26.4 {
            /*each { x, y, z, _ -> biomeContainer.getAndSetUnchecked(x, y, z, biomePalette[biomeCells[((y shr 2) shl 4) or ((z shr 2) shl 2) or (x shr 2)]]) }
            *///?} else {
            for (y in 0 until 4) for (z in 0 until 4) for (x in 0 until 4) {
                biomeContainer.getAndSetUnchecked(x, y, z, biomePalette[biomeCells[(y shl 4) or (z shl 2) or x]])
            }
            //?}
            val section = LevelChunkSection(blocks, biomeContainer).also { it.recalcBlockCounts() }
            Section(sent.sectionY(), section, sent.blockLight()?.let(::DataLayer), sent.skyLight()?.let(::DataLayer))
        })
    }

    /**
     * The server skips some stuff to save space, but Bobby needs the full chunk, so I add it back:
     * - sky light, if it wasn't sent. I work it out from the blocks;
     * - sections that are just air;
     * - full daylight in the empty sections above the ground.
     */
    fun complete(sent: List<Section>): Array<Section> {
        var sections = sent.toTypedArray()
        if (hasSky && sections.isNotEmpty() && ClientSkyLightEstimator.lacksSkyLight(sections)) {
            ClientSkyLightEstimator().estimate(sections, sectionCount, minSection, factory)?.let { sections = it.sections() }
        }
        val byHeight = sections.associateBy { it.y }
        val top = sections.maxOfOrNull { it.y } ?: Int.MIN_VALUE
        return Array(sectionCount) { i ->
            val y = minSection + i
            byHeight[y] ?: Section(y, LevelChunkSection(factory), null, if (hasSky && y > top) DataLayer(ByteArray(2048) { -1 }) else null)
        }
    }

    private inline fun each(what: (x: Int, y: Int, z: Int, cell: Int) -> Unit) {
        for (cell in 0 until 4096) what(cell and 15, cell shr 8, (cell shr 4) and 15, cell)
    }

    private fun biome(name: String): Holder<Biome> = biomesByName.getOrPut(name) {
        Identifier.tryParse(name)?.let { biomes.get(it).orElse(null) } ?: plains.also { Log.warn("This game has no biome {}: plains instead", name) }
    }

    /** If your version doesn't have a block (newer or modded server), I use stone. Air would leave a hole. */
    private fun state(name: String): BlockState = states.getOrPut(name) {
        blockState(name) ?: Blocks.STONE.defaultBlockState().also { Log.warn("This game has no block {}: stone instead", name) }
    }

    companion object {
        /** Turns a name like `minecraft:oak_stairs[facing=east,half=top]` into a block, or null if it doesn't exist. */
        fun blockState(name: String): BlockState? {
            val parsed = try {
                IdentityCodec.parse(name)
            } catch (_: IllegalArgumentException) {
                return null
            }
            val block = Identifier.tryParse(parsed.name())?.let { BuiltInRegistries.BLOCK.getOptional(it).orElse(null) } ?: return null
            return parsed.properties().fold(block.defaultBlockState()) { state, (key, value) ->
                block.stateDefinition.getProperty(key)?.let { having(state, it, value) } ?: state
            }
        }

        private fun <T : Comparable<T>> having(state: BlockState, property: Property<T>, value: String): BlockState =
            property.getValue(value).map { state.setValue(property, it) }.orElse(state)
    }
}
