package com.skystormer.bobbyserverside

import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection

/** One 16-block-high slice of a chunk. [y] says which slice it is. */
class Section(val y: Int, val blocks: LevelChunkSection, val blockLight: DataLayer?, val skyLight: DataLayer?)
