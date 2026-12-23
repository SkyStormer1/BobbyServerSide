package com.skystormer.bobbyserverside

import com.mojang.serialization.Lifecycle
import com.skystormer.bobbyserverside.lss.WireSectionCursor
import com.skystormer.bobbyserverside.lss.WireSectionCursor.WireColumn
import com.skystormer.bobbyserverside.lss.WireSectionCursor.WireContainer
import com.skystormer.bobbyserverside.lss.WireSectionCursor.WireSection
import io.netty.buffer.Unpooled
import net.minecraft.SharedConstants
import net.minecraft.core.MappedRegistry
import net.minecraft.core.RegistrationInfo
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BobbyServerSideTest {

    // --- Messages ---

    private fun <T : Any> again(codec: StreamCodec<FriendlyByteBuf, T>, sent: T): T {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        codec.encode(buf, sent)
        return codec.decode(buf).also { assertEquals(0, buf.readableBytes(), "all of it read") }
    }

    @Test
    fun `messages come out as they went in`() {
        val ask = again(Protocol.Ask.CODEC, Protocol.Ask(longArrayOf(Protocol.pack(-3, 7), 5), longArrayOf(0, 99)))
        assertArrayEquals(longArrayOf(Protocol.pack(-3, 7), 5), ask.chunks)
        assertArrayEquals(longArrayOf(0, 99), ask.times)
        val chunk = again(Protocol.Chunk.CODEC, Protocol.Chunk(-1, 2, "minecraft:overworld", 123, 1, 0, byteArrayOf(1, 2)))
        assertEquals(listOf(-1, 2, "minecraft:overworld", 123L), listOf(chunk.x, chunk.z, chunk.dimension, chunk.time))
        assertArrayEquals(byteArrayOf(1, 2), chunk.body)
        val welcome = again(Protocol.Welcome.CODEC, Protocol.Welcome(20, true, 256, true, 1))
        assertEquals(listOf(true, 256, 1), listOf(welcome.enabled, welcome.distance, welcome.flags))
        assertEquals(listOf(-3, 7), listOf(Protocol.x(Protocol.pack(-3, 7)), Protocol.z(Protocol.pack(-3, 7))))
    }

    @Test
    fun `an answer from another version is not read any further`() {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeVarInt(21).writeByte(9).writeByte(9)
        val welcome = Protocol.Welcome.CODEC.decode(buf)
        assertFalse(welcome.enabled)
        assertEquals(21, welcome.version)
        assertEquals(0, buf.readableBytes())
    }

    // --- Reading and saving a chunk ---

    private fun one(name: Int) = WireContainer(0, intArrayOf(name), LongArray(0))

    @Test
    fun `a chunk the server sent is read and saved block for block`() {
        val names = listOf("minecraft:air", "minecraft:stone", "minecraft:oak_stairs[facing=east,half=top,shape=straight,waterlogged=false]", "minecraft:desert", "minecraft:nosuchblock")
        val cells = IntArray(4096) { if (it == 0) 2 else if (it == 4095) 3 else if (it < 256) 1 else 0 }
        val body = WireSectionCursor.emit(
            WireColumn(
                names,
                listOf(
                    WireSection(MIN, 4096, 0, one(1), one(3), null, null),
                    WireSection(MIN + 1, 257, 0, WireContainer(4, intArrayOf(0, 1, 2, 4), WireSectionCursor.pack(cells, 4)), one(3), ByteArray(2048) { 0x11 }, ByteArray(2048) { -1 }),
                ),
            ),
            WireSectionCursor.Layout.V20,
        )
        val read = reader.read(body)
        assertEquals(COUNT, read.size)
        val again = saved.read(saved.write(ChunkPos(1, -2), read, 77, overSeen = false))!!
        for (sections in listOf(read, again)) {
            assertEquals(Blocks.STONE, sections[0].blocks.getBlockState(5, 5, 5).block)
            assertEquals(names[2], names[2].takeIf { ChunkReader.blockState(it) == sections[1].blocks.getBlockState(0, 0, 0) })
            assertEquals(Blocks.STONE, sections[1].blocks.getBlockState(1, 0, 0).block)
            assertEquals(Blocks.STONE, sections[1].blocks.getBlockState(15, 15, 15).block, "a block this game does not have is not a hole")
            assertTrue(sections[1].blocks.getBlockState(3, 3, 3).isAir)
            assertEquals(1, sections[1].blockLight!!.get(4, 4, 4))
            assertEquals(15, sections[COUNT - 1].skyLight!!.get(0, 0, 0), "open sky above")
        }
        //? if >=26.4 {
        /*assertTrue(again[1].blocks.getBiome(0, 0, 0).unwrapKey().get().identifier().path == "desert")
        *///?} else {
        assertTrue(again[1].blocks.getNoiseBiome(0, 0, 0).unwrapKey().get().identifier().path == "desert")
        //?}
    }

    @Test
    fun `a saved chunk says where it is from`() {
        val sections = world { _, _ -> Blocks.STONE.defaultBlockState() }
        assertEquals(Held(Origin.SERVER, 50), SavedChunk.held(saved.write(ChunkPos(0, 0), sections, 50, overSeen = false)))
        assertEquals(Held(Origin.SERVER_OVER_SEEN, 50), SavedChunk.held(saved.write(ChunkPos(0, 0), sections, 50, overSeen = true)))
        assertEquals(Held.NOTHING, SavedChunk.held(null))
        assertEquals(Origin.BLUEMAP, SavedChunk.held(CompoundTag().apply { putInt("DataVersion", version); putBoolean("skysmapexposer_bluemap", true) }).origin)
        assertEquals(Held(Origin.SEEN, 940), SavedChunk.held(CompoundTag().apply { putInt("DataVersion", version); putLong("age", 1_000_000) }), "Bobby's own, a minute early")
    }

    @Test
    fun `a chunk of another version of the game is not read`() {
        val tag = saved.write(ChunkPos(0, 0), world { _, _ -> Blocks.STONE.defaultBlockState() }, 5, overSeen = false)
        tag.putInt("DataVersion", 1)
        assertNull(saved.read(tag))
        // The server's own can be had again; yours cannot.
        assertEquals(Held(Origin.SERVER, 0L), SavedChunk.held(tag), "asked for as if there were nothing, as Bobby cannot show it")
        assertEquals(Origin.BLUEMAP, SavedChunk.held(CompoundTag().apply { putInt("DataVersion", 1); putBoolean("skysmapexposer_bluemap", true) }).origin)
        assertEquals(Origin.SEEN_OTHER_VERSION, SavedChunk.held(CompoundTag().apply { putInt("DataVersion", 1); putLong("age", 1_000_000) }).origin)
        val over = saved.write(ChunkPos(0, 0), world { _, _ -> Blocks.STONE.defaultBlockState() }, 5, overSeen = true)
        over.putInt("DataVersion", 1)
        assertEquals(Origin.SEEN_OTHER_VERSION, SavedChunk.held(over).origin)
    }

    // --- What replaces what ---

    @Test
    fun `better land replaces worse, never the other way round`() {
        fun action(origin: Origin, time: Long, sent: Long, update: Boolean = true) = Rules.action(Held(origin, time), sent, update)
        assertEquals(Rules.Action.REPLACE, action(Origin.NOTHING, 0, 1))
        assertEquals(Rules.Action.REPLACE, action(Origin.BLUEMAP, 0, 1))
        assertEquals(Rules.Action.REPLACE, action(Origin.SERVER, 10, 11))
        assertEquals(Rules.Action.KEEP, action(Origin.SERVER, 10, 9))
        assertEquals(Rules.Action.MERGE, action(Origin.SEEN, 10, 11))
        assertEquals(Rules.Action.KEEP, action(Origin.SEEN, 10, 10))
        assertEquals(Rules.Action.KEEP, action(Origin.SEEN, 10, 11, update = false))
        assertEquals(Rules.Action.MERGE, action(Origin.SERVER_OVER_SEEN, 10, 11), "what was kept once stays kept")
        assertEquals(Rules.Action.KEEP, action(Origin.SERVER_OVER_SEEN, 10, 11, update = false), "you visited that too")
        assertEquals(Rules.Action.KEEP, action(Origin.SEEN_OTHER_VERSION, 0, Long.MAX_VALUE))
    }

    @Test
    fun `ores and chests you saw stay where the server hides them, mined ones go, new builds come`() {
        val stone = Blocks.STONE.defaultBlockState()
        val air = Blocks.AIR.defaultBlockState()
        val mine = world { y, cell ->
            when {
                y == 5 && cell == 0 -> Blocks.DIAMOND_ORE.defaultBlockState()
                y == 5 && cell == 1 -> Blocks.CHEST.defaultBlockState()
                y == 5 && cell == 2 -> Blocks.GOLD_ORE.defaultBlockState()
                y == 5 && cell == 3 -> Blocks.DIRT.defaultBlockState()
                y == 6 && cell == 4 -> air
                y < 40 -> stone
                else -> air
            }
        }
        val sent = world { y, cell ->
            when {
                y == 5 && cell == 2 -> air
                y < 40 -> stone
                y == 40 && cell == 9 -> Blocks.OAK_PLANKS.defaultBlockState()
                else -> air
            }
        }
        // As the server sends it, that section has something else in it too, or it would count as hidden whole.
        sent[0].blocks.setBlockState(9, 9, 9, Blocks.GRANITE.defaultBlockState(), false)
        val merged = KeepSeen.merge(sent, mine)
        assertEquals(Blocks.DIAMOND_ORE, merged[0].blocks.getBlockState(0, 5, 0).block)
        assertEquals(Blocks.CHEST, merged[0].blocks.getBlockState(1, 5, 0).block)
        assertTrue(merged[0].blocks.getBlockState(2, 5, 0).isAir, "mined")
        assertEquals(Blocks.STONE, merged[0].blocks.getBlockState(3, 5, 0).block, "plain ground is never hidden, so it changed")
        assertEquals(Blocks.STONE, merged[0].blocks.getBlockState(4, 6, 0).block, "filled in since")
        assertEquals(Blocks.OAK_PLANKS, merged[2].blocks.getBlockState(9, 8, 0).block, "built since")
        assertEquals(Blocks.STONE, sent[0].blocks.getBlockState(0, 5, 0).block, "what was sent is not changed itself")
    }

    @Test
    fun `a cave you explored stays where the server sends one solid block`() {
        val air = Blocks.AIR.defaultBlockState()
        val stone = Blocks.STONE.defaultBlockState()
        val mine = world { y, cell -> if (y in 4..8 && cell < 100) air else if (y < 40) stone else air }
        val merged = KeepSeen.merge(world { y, _ -> if (y < 40) stone else air }, mine)
        assertTrue(merged[0].blocks.getBlockState(0, 5, 0).isAir)
    }

    @Test
    fun `what is in a chest stays with the chest and goes with it`() {
        val chest = Blocks.CHEST.defaultBlockState()
        val old = world { y, cell -> if (y == 1 && cell < 2) chest else Blocks.STONE.defaultBlockState() }
        val now = world { y, cell -> if (y == 1 && cell == 0) chest else Blocks.STONE.defaultBlockState() }
        val tag = CompoundTag()
        val list = ListTag()
        for (x in 0..1) list.add(CompoundTag().apply { putInt("x", 32 + x); putInt("y", MIN * 16 + 1); putInt("z", -16); putString("id", "chest$x") })
        tag.put("block_entities", list)
        val kept = SavedChunk.blockEntitiesStillThere(tag, old, now, MIN)
        assertEquals(listOf("chest0"), kept.map { (it as CompoundTag).getStringOr("id", "") })
    }

    // --- What to ask for ---

    private fun Wanted.fresh(distance: Int, skip: (Long) -> Boolean = { false }): Wanted.Next {
        repeat(Wanted.SLOW_TICKS) { next(0, 0, distance, skip)?.let { return it } }
        error("never time")
    }

    private fun Wanted.known(distance: Int, time: Long = 0): Wanted {
        fresh(distance).lookUp.forEach { lookedUp(it, time, keep = false) }
        return this
    }

    @Test
    fun `every chunk around you is asked for once looked up, the nearest first`() {
        val all = ArrayList<Long>()
        Wanted.nearestFirst(10, -10, 3) { all.add(it) }
        assertEquals(49, all.toSet().size)
        assertEquals(49, all.size, "none twice")
        val wanted = Wanted()
        assertEquals(0, wanted.fresh(2).chunks.size, "not before Bobby was looked at")
        val asked = Wanted().known(2).fresh(2)
        assertEquals(25, asked.chunks.size)
        assertEquals(Protocol.pack(0, 0), asked.chunks[0])
        assertTrue(asked.times.all { it == 0L })
    }

    @Test
    fun `what is answered is not asked for again until it changes`() {
        val at = Protocol.pack(1, 1)
        val wanted = Wanted().known(1, time = 5)
        assertTrue(at in wanted.fresh(1).chunks)
        assertTrue(wanted.arrived(at))
        assertFalse(at in wanted.fresh(1).chunks, "being saved")
        wanted.saved(at, 60)
        assertFalse(at in wanted.fresh(1).chunks)
        wanted.changed(at)
        val next = wanted.fresh(1)
        assertEquals(60L, next.times[next.chunks.indexOf(at)], "and the server is told what we have")
    }

    @Test
    fun `a change while the chunk is being saved is not missed`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0)
        wanted.fresh(0)
        wanted.arrived(at)
        wanted.changed(at)
        assertFalse(at in wanted.fresh(0).chunks)
        wanted.saved(at, 60)
        assertTrue(at in wanted.fresh(0).chunks)
    }

    @Test
    fun `a chunk that will not save is given up on after three tries`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0)
        repeat(3) {
            assertTrue(at in wanted.fresh(0).chunks)
            wanted.arrived(at)
            wanted.saved(at, null)
        }
        assertFalse(at in wanted.fresh(0).chunks)
    }

    @Test
    fun `land you are in and land not to be touched is not asked for`() {
        val wanted = Wanted()
        wanted.fresh(1).lookUp.forEach { wanted.lookedUp(it, 5, keep = it == Protocol.pack(1, 0)) }
        val next = wanted.fresh(1) { it == Protocol.pack(0, 0) }
        assertEquals(7, next.chunks.size)
    }

    @Test
    fun `no more is asked for at once than the server takes`() {
        val wanted = Wanted()
        repeat(4) { wanted.known(20) }
        assertEquals(Protocol.MAX_ASKED, wanted.fresh(20).chunks.size)
        assertNotNull(wanted)
    }

    @Test
    fun `a chunk memory ran out on is asked for again, however often`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0)
        repeat(5) {
            assertTrue(at in wanted.fresh(0).chunks)
            wanted.arrived(at)
            wanted.notSaved(at)
        }
        wanted.withdraw()
        assertEquals(0, wanted.waitingFor)
        assertTrue(at in wanted.fresh(0).chunks, "and after a pause too")
    }

    @Test
    fun `what is far behind is forgotten, so travelling does not fill the memory, and it is looked up again on the way back`() {
        val wanted = Wanted()
        var most = 0
        for (x in 0..5000 step 10) {
            wanted.forgetFar(x, 0, 10)
            Wanted.nearestFirst(x, 0, 5) { wanted.lookedUp(it, 7, keep = true); true }
            most = maxOf(most, wanted.remembered)
        }
        assertTrue(most < 2 * 11 * 40, "$most")
        wanted.forgetFar(0, 0, 10)
        assertEquals(121, wanted.fresh(5).lookUp.size)
        assertFalse(wanted.forgetFar(7, 0, 10), "not on every step")
    }

    /**
     * Answers as the server does (its `IncomingRequestRouter`): what it has begun to send it only sends again to who says to
     * have nothing. Anyone else is told at once that theirs is up to date, even while the chunk is still on its way.
     */
    private class Server(private val wanted: Wanted) {
        private val sent = HashSet<Long>()

        /** Whether [at] is sent for the list [next]; if it was asked for and is not, the answer goes to [wanted]. */
        fun sends(next: Wanted.Next, at: Long): Boolean {
            val i = next.chunks.indexOf(at)
            if (i < 0) return false
            if (sent.add(at) || next.times[i] == 0L) return true
            wanted.answered(at)
            return false
        }

        fun change(at: Long) {
            sent.remove(at)
            wanted.changed(at)
        }
    }

    @Test
    fun `a newer copy that was let go of comes again, though the server takes it as delivered`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0, time = 5)
        val server = Server(wanted)
        assertTrue(server.sends(wanted.fresh(0), at))
        wanted.notSaved(at)
        assertTrue(server.sends(wanted.fresh(0), at), "no room, or out of memory")
        wanted.arrived(at)
        wanted.saved(at, null)
        assertTrue(server.sends(wanted.fresh(0), at), "or not saved")
        wanted.arrived(at)
        wanted.saved(at, 60)
        assertFalse(at in wanted.fresh(0).chunks)
        server.change(at)
        assertEquals(60L, wanted.fresh(0).times[0], "and what we have counts again after that")
    }

    @Test
    fun `asked for again while it is on its way, it is not taken as delivered`() {
        val at = Protocol.pack(0, 0)
        // The answer first, then the chunk; the chunk first, then the answer; the answer while it is being saved.
        for (order in 0..2) for (fails in listOf(false, true)) {
            val wanted = Wanted().known(0, time = 5)
            val server = Server(wanted)
            assertTrue(server.sends(wanted.fresh(0), at))
            val again = wanted.fresh(0)
            if (order == 0) assertFalse(server.sends(again, at))
            if (fails && order == 1) wanted.notSaved(at) else wanted.arrived(at)
            if (order > 0) assertFalse(server.sends(again, at))
            if (!(fails && order == 1)) wanted.saved(at, if (fails) null else 60)
            assertEquals(fails, server.sends(wanted.fresh(0), at), "order $order, fails $fails")
        }
    }

    @Test
    fun `what was lost is not forgotten on a long trip`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0, time = 5)
        val server = Server(wanted)
        assertTrue(server.sends(wanted.fresh(0), at))
        wanted.notSaved(at)
        wanted.forgetFar(500, 0, 10)
        wanted.forgetFar(0, 0, 10)
        assertEquals(1, wanted.fresh(0).lookUp.size)
        wanted.lookedUp(at, 5, keep = false)
        assertTrue(server.sends(wanted.fresh(0), at))
    }

    @Test
    fun `a second copy that comes while the first is saved is not lost`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0, time = 5)
        val server = Server(wanted)
        assertTrue(server.sends(wanted.fresh(0), at))
        assertTrue(wanted.arrived(at))
        assertFalse(wanted.arrived(at))
        wanted.saved(at, 60)
        assertTrue(server.sends(wanted.fresh(0), at))
    }

    @Test
    fun `a change told of while the older copy is on its way is not missed`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0)
        wanted.fresh(0)
        wanted.changed(at)
        wanted.arrived(at)
        wanted.saved(at, 60)
        assertTrue(at in wanted.fresh(0).chunks)
        wanted.changed(at)
        wanted.answered(at)
        assertTrue(at in wanted.fresh(0).chunks, "nor when the answer was that ours is up to date")
        wanted.answered(at)
        assertFalse(at in wanted.fresh(0).chunks)
    }

    @Test
    fun `everything is looked at again when the rules change`() {
        val wanted = Wanted()
        wanted.fresh(1).lookUp.forEach { wanted.lookedUp(it, 5, keep = true) }
        assertEquals(0, wanted.fresh(1).chunks.size)
        wanted.lookAgain()
        assertEquals(9, wanted.fresh(1).lookUp.size)
    }

    // --- Memory ---

    @Test
    fun `memory is judged by what lasts, and a level is left further down than it is reached`() {
        var used = 0.5
        var now = 0L
        val guard = MemoryGuard({ used }, { now })
        fun after(share: Double, rubbish: Double = share): MemoryGuard.Level {
            repeat(3) {
                used = rubbish
                guard.tick()
                used = share
                now += MemoryGuard.BUCKET_MS
                guard.tick()
            }
            return guard.level
        }
        assertEquals(MemoryGuard.Level.FINE, after(0.5, rubbish = 0.97), "rubbish that is cleared does not count")
        assertEquals(MemoryGuard.Level.CLOSE, after(0.82))
        assertEquals(MemoryGuard.Level.CLOSE, after(0.77), "not yet")
        assertEquals(MemoryGuard.Level.LOW, after(0.92))
        assertEquals(MemoryGuard.Level.LOW, after(0.85))
        assertEquals(MemoryGuard.Level.CLOSE, after(0.78))
        assertEquals(MemoryGuard.Level.FINE, after(0.6))
        guard.ranOut()
        assertEquals(MemoryGuard.Level.LOW, after(0.5), "for a while, whatever is measured")
    }

    @Test
    fun `one warning is enough for an hour`() {
        val warnings = Seldom()
        assertTrue(warnings.now(1000))
        assertFalse((1..59).any { warnings.now(1000 + it * 60_000L) })
        assertTrue(warnings.now(1000 + 60 * 60_000L))
    }

    @Test
    fun `the lower render distance advised has about half the chunks`() {
        for (distance in listOf(32, 64, 100)) {
            fun chunks(d: Int) = (2 * d + 1) * (2 * d + 1).toDouble()
            assertEquals(0.5, chunks(MemoryGuard.lower(distance)) / chunks(distance), 0.05)
        }
    }

    /** A world of three sections with something in them; [cell] counts x + z * 16. */
    private fun world(block: (y: Int, cell: Int) -> BlockState): Array<Section> = Array(COUNT) { s ->
        val blocks = LevelChunkSection(factory)
        for (y in 0 until 16) for (cell in 0 until 256) blocks.setBlockState(cell and 15, y, cell shr 4, block(s * 16 + y, cell), false)
        Section(MIN + s, blocks, null, null)
    }

    private companion object {
        const val MIN = -4
        const val COUNT = 24

        init {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        val version: Int get() = SharedConstants.getCurrentVersion().dataVersion().version()
        val biomes by lazy {
            val registry = MappedRegistry(Registries.BIOME, Lifecycle.stable())
            //? if >=26.3 {
            val vanilla = VanillaRegistries.createWorldLookup()
            //?} else {
            /*val vanilla = VanillaRegistries.createLookup()
            *///?}
            vanilla.lookupOrThrow(Registries.BIOME).listElements().forEach { registry.register(it.key(), it.value(), RegistrationInfo.BUILT_IN) }
            registry.freeze()
        }
        val factory: PalettedContainerFactory by lazy { PalettedContainerFactory.create(RegistryAccess.ImmutableRegistryAccess(listOf(biomes)).freeze()) }
        val reader by lazy { ChunkReader(factory, biomes, MIN, COUNT, hasSky = true) }
        val saved by lazy { SavedChunk(factory, MIN, COUNT) }
    }
}
