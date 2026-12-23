package com.skystormer.bobbyserverside

import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection

/** One 16-block-high piece of a chunk, at section height [y]. */
class Section(val y: Int, val blocks: LevelChunkSection, val blockLight: DataLayer?, val skyLight: DataLayer?)
