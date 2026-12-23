package com.skystormer.bobbyserverside

import de.johni0702.minecraft.bobby.ChunkSerializer
import de.johni0702.minecraft.bobby.FakeChunkManager
import de.johni0702.minecraft.bobby.FakeChunkStorage
import de.johni0702.minecraft.bobby.ext.ClientChunkCacheExt
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.ListTag
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.PalettedContainerFactory
import net.minecraft.world.level.chunk.status.ChunkStatus
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.function.LongPredicate
import java.util.function.Supplier

/**
 * Land sent for one level, on its way into Bobby. A chunk is only ever in memory: it is turned into Bobby's form as it
 * comes, saved, and let go of. With too much waiting nothing more is asked for ([full]), so it never piles up.
 */
class Land private constructor(val level: ClientLevel, private val bobby: FakeChunkManager, private val storage: FakeChunkStorage) {

    private val dimension = level.dimension().identifier().toString()
    private val factory = PalettedContainerFactory.create(level.registryAccess())
    private val reader = ChunkReader(
        factory, level.registryAccess().lookupOrThrow(Registries.BIOME), level.minSectionY, level.sectionsCount, level.dimensionType().hasSkyLight(),
    )
    private val savedChunks = SavedChunk(factory, level.minSectionY, level.sectionsCount)
    val wanted = Wanted()

    /** When each real chunk was unloaded (ms), or [LOADED] while the server has it loaded for you. */
    private val real = ConcurrentHashMap<Long, Long>()
    private val waitingBytes = AtomicLong()
    private val waiting = AtomicInteger()
    private val toShow = ConcurrentLinkedQueue<Pair<ChunkPos, Supplier<LevelChunk>>>()

    /** Saved but not shown, as there was too little memory. Client thread only. */
    private val notShown = LongLinkedOpenHashSet()
    private var withdrawn = false

    private var ticks = 0

    @Volatile private var closed = false
    @Volatile private var written: CompletableFuture<*> = CompletableFuture.completedFuture(null)

    // For the status line.
    val received = AtomicInteger()
    val receivedBytes = AtomicLong()
    val saved = AtomicInteger()
    val kept = AtomicInteger()
    val merged = AtomicInteger()
    val failed = AtomicInteger()
    val workNanos = AtomicLong()
    val mostWaitingBytes = AtomicLong()
    val inWork: Int get() = waiting.get()
    val yetToShow: Int get() = toShow.size
    var longestShow = 0L
    val leftOut: Int get() = notShown.size

    /** Whether to ask for nothing more until some of what came is saved. */
    val full: Boolean get() = waitingBytes.get() > ASK_BELOW_BYTES || waiting.get() > MAX_WAITING || toShow.size > MAX_TO_SHOW

    fun loadedReal(x: Int, z: Int) {
        real[Protocol.pack(x, z)] = LOADED
    }

    fun unloadedReal(x: Int, z: Int) {
        val now = System.currentTimeMillis()
        val at = Protocol.pack(x, z)
        // Said long after the fact for some, see [forgetFar].
        if (!real.replace(at, LOADED, now)) return
        wanted.leftRealChunk(at, now / 1000L)
    }

    /** Whether the chunk is the server's own now, or was a moment ago: Bobby saves it as you leave it, which takes a little. */
    private fun isReal(at: Long): Boolean = real[at]?.let { it == LOADED || System.currentTimeMillis() - it < SAVES_WITHIN_MS } == true

    /**
     * Client thread, every tick: forgets what is far away. The server tells of changes no further than it sends, at
     * [serverDistance], so what is known of chunks beyond that must not be trusted when you come back either.
     */
    fun forgetFar(distance: Int, serverDistance: Int) {
        val at = Minecraft.getInstance().player?.chunkPosition() ?: return
        if (!wanted.forgetFar(at.x(), at.z(), minOf(distance + FORGET_BEYOND, serverDistance))) return
        val now = System.currentTimeMillis()
        // After a teleport the game lets go of some chunks without a word: they are not the server's any more.
        for ((chunk, since) in real) if (since == LOADED && !isShownReal(Protocol.x(chunk), Protocol.z(chunk)) && real.replace(chunk, LOADED, now)) wanted.lookAgain(chunk)
        real.values.removeIf { it != LOADED && now - it > SAVES_WITHIN_MS }
        notShown.removeIf(LongPredicate { !bobby.shouldBeLoaded(Protocol.x(it), Protocol.z(it)) })
    }

    /** Client thread: whether the game has the server's own chunk there now, not one of Bobby's. */
    private fun isShownReal(x: Int, z: Int) = bobby.getChunk(x, z) == null && level.chunkSource.getChunk(x, z, ChunkStatus.FULL, false) != null

    /** Tells the server to send nothing more: it only goes by the last list. */
    fun withdraw(): Protocol.Ask {
        wanted.withdraw()
        return Protocol.Ask(LongArray(0), LongArray(0))
    }

    /** Client thread, every tick: the next list for the server, or null. */
    fun ask(distance: Int): Protocol.Ask? {
        val player = Minecraft.getInstance().player ?: return null
        // The server is still sending the chunks right around you itself.
        if (ticks < SETTLING_TICKS && ++ticks < SETTLING_TICKS) return null
        if (MemoryGuard.game.level == MemoryGuard.Level.LOW) {
            if (withdrawn) return null
            // Takes back what was asked for and not sent yet.
            withdrawn = true
            return withdraw()
        }
        withdrawn = false
        if (full) return null
        val next = wanted.next(player.chunkPosition().x(), player.chunkPosition().z(), distance, ::isReal) ?: return null
        for (at in next.lookUp) lookUp(at)
        return if (next.chunks.isEmpty()) null else Protocol.Ask(next.chunks, next.times)
    }

    /** As it is in the file. Bobby's own `loadTag` says "nothing" for a chunk of another version of the game, which is still land of yours. */
    private fun stored(pos: ChunkPos) = storage.read(pos)

    private fun lookUp(at: Long) {
        stored(ChunkPos(Protocol.x(at), Protocol.z(at))).handle { tag, error ->
            // What cannot be read is not known to be anything, so it is left alone.
            val held = if (error == null) SavedChunk.held(tag.orElse(null)) else null
            onClient { wanted.lookedUp(at, held?.time ?: 0L, keep = held == null || held.origin == Origin.SEEN_OTHER_VERSION || (held.origin.hasSeenGround && !Settings.current.updateSeen)) }
        }
    }

    /** Client thread. */
    fun receive(chunk: Protocol.Chunk) {
        if (chunk.dimension != dimension) return
        if (!Settings.current.enabled) return wanted.notSaved(Protocol.pack(chunk.x, chunk.z))
        accept(chunk.x, chunk.z, chunk.time, chunk.body.size.toLong()) {
            require(chunk.codec == 0.toByte()) { "packed as ${chunk.codec}, which was not asked for" }
            reader.read(chunk.body)
        }
    }

    fun complete(sent: List<Section>): Array<Section> = reader.complete(sent)

    /**
     * Client thread. [sections] is called on a working thread. [time] is the second the chunk is from. [done] hears
     * whether it was dealt with; false when it was let go of.
     */
    fun accept(x: Int, z: Int, time: Long, bytes: Long, done: (Boolean) -> Unit = {}, sections: () -> Array<Section>) {
        val at = Protocol.pack(x, z)
        if (waitingBytes.get() + bytes > MAX_BYTES) {
            wanted.notSaved(at)
            return done(false)
        }
        if (!wanted.arrived(at)) return done(false)
        received.incrementAndGet()
        receivedBytes.addAndGet(bytes)
        waiting.incrementAndGet()
        waitingBytes.addAndGet(bytes).let { now -> mostWaitingBytes.accumulateAndGet(now, ::maxOf) }
        WORKERS.execute {
            var result: Long? = null
            var again = false
            try {
                if (!closed) result = save(ChunkPos(x, z), at, time, sections)
            } catch (e: OutOfMemoryError) {
                MemoryGuard.game.ranOut()
                again = true
            } catch (_: TimeoutException) {
                // Bobby's files are busy, most likely with loading what you see: no fault of this chunk.
                again = true
            } catch (e: Exception) {
                if (failed.incrementAndGet() <= MAX_SAID) Log.warn("Could not save chunk {}, {}: {}", x, z, e.toString())
            } finally {
                waiting.decrementAndGet()
                waitingBytes.addAndGet(-bytes)
                onClient { if (again) wanted.notSaved(at) else wanted.saved(at, result) }
                done(result != null)
            }
        }
    }

    /** Returns the second Bobby's copy is from now. */
    private fun save(pos: ChunkPos, at: Long, time: Long, sent: () -> Array<Section>): Long {
        written.get(30, TimeUnit.SECONDS)
        val started = System.nanoTime()
        val old = stored(pos).get(30, TimeUnit.SECONDS).orElse(null)
        val held = SavedChunk.held(old)
        val action = Rules.action(held, time, Settings.current.updateSeen)
        if (action == Rules.Action.KEEP) {
            kept.incrementAndGet()
            return held.time
        }
        var sections = sent()
        var blockEntities = ListTag()
        if (action == Rules.Action.MERGE) {
            // What it has cannot be told, so it stays whole.
            val mine = savedChunks.read(old!!) ?: return held.time.also { kept.incrementAndGet() }
            sections = KeepSeen.merge(sections, mine)
            blockEntities = SavedChunk.blockEntitiesStillThere(old, mine, sections, level.minSectionY)
            merged.incrementAndGet()
        }
        val tag = savedChunks.write(pos, sections, time, overSeen = action == Rules.Action.MERGE, blockEntities)
        // The real one came meanwhile, or is just being saved by Bobby.
        if (closed || isReal(at)) return held.time
        storage.save(pos, tag)
        // Bobby writes on a thread of its own and says nothing back: waited for now and then, or it would pile up there.
        if (saved.incrementAndGet() % WRITTEN_EVERY == 0) {
            // Only to wait for: one failed write, maybe of Bobby's own, must not stop all that come after it.
            written = storage.synchronize(false).exceptionally { error ->
                if (failed.incrementAndGet() <= MAX_SAID) Log.warn("Bobby could not write a chunk: {}", error.toString())
                null
            }
        }
        if (bobby.shouldBeLoaded(pos.x(), pos.z())) {
            if (roomToShow()) toShow.add(pos to ChunkSerializer.deserialize(pos, tag, level).right) else onClient { notShown.add(at) }
        }
        workNanos.addAndGet(System.nanoTime() - started)
        return time
    }

    /** Client thread, every tick: puts what was saved in place of what Bobby shows, for a few milliseconds at most. */
    fun show() {
        if (!roomToShow()) {
            // Whole chunks, in memory until they are shown: let go of, and read again from Bobby's files later.
            while (true) notShown.add((toShow.poll() ?: break).first.let { Protocol.pack(it.x(), it.z()) })
            return
        }
        showLeftOut()
        val started = System.nanoTime()
        while (System.nanoTime() - started < SHOW_NANOS) {
            val (pos, chunk) = toShow.poll() ?: break
            val (x, z) = pos.x() to pos.z()
            if (!bobby.shouldBeLoaded(x, z)) continue
            if (isShownReal(x, z)) continue
            // In this order: the old one takes its light with it, and making the new one puts its own there. Also stops a load under way.
            bobby.unload(x, z, false)
            bobby.load(x, z, chunk.get())
        }
        longestShow = maxOf(longestShow, System.nanoTime() - started)
    }

    private fun roomToShow() = MemoryGuard.game.level == MemoryGuard.Level.FINE

    /** There is room again: a few at a time, so that it can be seen to run out. What came into view since, Bobby loaded itself. */
    private fun showLeftOut() {
        if (toShow.size >= SHOW_AGAIN) return
        repeat(minOf(SHOW_AGAIN, notShown.size)) {
            val at = notShown.removeFirstLong()
            val pos = ChunkPos(Protocol.x(at), Protocol.z(at))
            if (!bobby.shouldBeLoaded(pos.x(), pos.z())) return@repeat
            WORKERS.execute {
                try {
                    if (closed) return@execute
                    storage.loadTag(pos).get(30, TimeUnit.SECONDS).ifPresent { toShow.add(pos to ChunkSerializer.deserialize(pos, it, level).right) }
                } catch (e: OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                    onClient { notShown.add(at) }
                } catch (_: TimeoutException) {
                    onClient { notShown.add(at) }
                } catch (e: Exception) {
                    if (failed.incrementAndGet() <= MAX_SAID) Log.warn("Could not show chunk {}, {}: {}", pos.x(), pos.z(), e.toString())
                }
            }
        }
    }

    fun close() {
        closed = true
        toShow.clear()
    }

    private fun onClient(what: () -> Unit) = Minecraft.getInstance().execute { if (!closed) what() }

    companion object {
        private const val LOADED = Long.MAX_VALUE
        private const val SETTLING_TICKS = 40
        private const val SAVES_WITHIN_MS = 10_000L
        private const val MAX_BYTES = 64L shl 20
        private const val ASK_BELOW_BYTES = 48L shl 20
        private const val MAX_WAITING = 2000
        private const val MAX_TO_SHOW = 1500
        private const val WRITTEN_EVERY = 64
        private const val FORGET_BEYOND = 32
        private const val SHOW_AGAIN = 24
        private const val SHOW_NANOS = 4_000_000L
        private const val MAX_SAID = 5

        private val WORKERS = Runtime.getRuntime().availableProcessors().let { cores ->
            val number = AtomicInteger()
            Executors.newFixedThreadPool((cores / 2).coerceIn(2, 6)) { work ->
                Thread(work, "Bobby Server Side ${number.incrementAndGet()}").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY - 1
                }
            }
        }

        /** Or why Bobby cannot be given anything in [level]. */
        fun of(level: ClientLevel): Result<Land> {
            val bobby = (level.chunkSource as? ClientChunkCacheExt)?.bobby_getFakeChunkManager()
                ?: return Result.failure(IllegalStateException("Bobby is switched off"))
            val storage = bobby.storage
                ?: return Result.failure(IllegalStateException("Bobby's \"dynamic multi-world\" setting is on, which this does not work with"))
            return Result.success(Land(level, bobby, storage))
        }
    }
}
