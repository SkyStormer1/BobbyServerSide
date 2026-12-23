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
 * Takes the land the server sends and puts it into Bobby. I don't store chunks anywhere else: each one gets converted, saved and
 * then dropped from memory. If too many are waiting, I stop asking for more ([full]) so it doesn't eat all your memory.
 */
class Land private constructor(val level: ClientLevel, private val bobby: FakeChunkManager, private val storage: FakeChunkStorage) {

    private val dimension = level.dimension().identifier().toString()
    private val factory = PalettedContainerFactory.create(level.registryAccess())
    private val reader = ChunkReader(
        factory, level.registryAccess().lookupOrThrow(Registries.BIOME), level.minSectionY, level.sectionsCount, level.dimensionType().hasSkyLight(),
    )
    private val savedChunks = SavedChunk(factory, level.minSectionY, level.sectionsCount)
    val wanted = Wanted()

    /** When each real chunk was unloaded (in ms), or [LOADED] if it is loaded now. */
    private val real = ConcurrentHashMap<Long, Long>()
    private val waitingBytes = AtomicLong()
    private val waiting = AtomicInteger()
    private val toShow = ConcurrentLinkedQueue<Pair<ChunkPos, Supplier<LevelChunk>>>()

    /** Saved but not shown yet because memory was low. Client thread only. */
    private val notShown = LongLinkedOpenHashSet()
    private var withdrawn = false

    private var ticks = 0

    @Volatile private var closed = false
    @Volatile private var written: CompletableFuture<*> = CompletableFuture.completedFuture(null)

    // Numbers for the status line.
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

    /** True if I should stop asking until some of the waiting chunks are saved. */
    val full: Boolean get() = waitingBytes.get() > ASK_BELOW_BYTES || waiting.get() > MAX_WAITING || toShow.size > MAX_TO_SHOW

    fun loadedReal(x: Int, z: Int) {
        real[Protocol.pack(x, z)] = LOADED
    }

    fun unloadedReal(x: Int, z: Int) {
        val now = System.currentTimeMillis()
        val at = Protocol.pack(x, z)
        // The game reports some of these late, see [forgetFar].
        if (!real.replace(at, LOADED, now)) return
        wanted.leftRealChunk(at, now / 1000L)
    }

    /** True if the real chunk is loaded, or was a moment ago. Bobby saves a chunk when you leave it, and that takes a few seconds. */
    private fun isReal(at: Long): Boolean = real[at]?.let { it == LOADED || System.currentTimeMillis() - it < SAVES_WITHIN_MS } == true

    /**
     * Runs every tick on the client thread. Forgets chunks that are far away. The server only tells me about changes within the
     * distance it sends ([serverDistance]), so anything I knew about chunks beyond that may be out of date when you come back.
     */
    fun forgetFar(distance: Int, serverDistance: Int) {
        val at = Minecraft.getInstance().player?.chunkPosition() ?: return
        if (!wanted.forgetFar(at.x(), at.z(), minOf(distance + FORGET_BEYOND, serverDistance))) return
        val now = System.currentTimeMillis()
        // After a teleport, the game drops some chunks without telling me. Those are no longer live chunks.
        for ((chunk, since) in real) if (since == LOADED && !isShownReal(Protocol.x(chunk), Protocol.z(chunk)) && real.replace(chunk, LOADED, now)) wanted.lookAgain(chunk)
        real.values.removeIf { it != LOADED && now - it > SAVES_WITHIN_MS }
        notShown.removeIf(LongPredicate { !bobby.shouldBeLoaded(Protocol.x(it), Protocol.z(it)) })
    }

    /** Client thread: true if the real chunk is loaded there now, not one of Bobby's. */
    private fun isShownReal(x: Int, z: Int) = bobby.getChunk(x, z) == null && level.chunkSource.getChunk(x, z, ChunkStatus.FULL, false) != null

    /** Tells the server to stop sending. It only looks at the last list I sent, so I send an empty one. */
    fun withdraw(): Protocol.Ask {
        wanted.withdraw()
        return Protocol.Ask(LongArray(0), LongArray(0))
    }

    /** Client thread, every tick: the next list of chunks to ask for, or null if there is nothing to ask now. */
    fun ask(distance: Int): Protocol.Ask? {
        val player = Minecraft.getInstance().player ?: return null
        // Wait a moment: the server is still sending the normal chunks around you.
        if (ticks < SETTLING_TICKS && ++ticks < SETTLING_TICKS) return null
        if (MemoryGuard.game.level == MemoryGuard.Level.LOW) {
            if (withdrawn) return null
            // Cancel what I asked for but haven't gotten yet.
            withdrawn = true
            return withdraw()
        }
        withdrawn = false
        if (full) return null
        val next = wanted.next(player.chunkPosition().x(), player.chunkPosition().z(), distance, ::isReal) ?: return null
        for (at in next.lookUp) lookUp(at)
        return if (next.chunks.isEmpty()) null else Protocol.Ask(next.chunks, next.times)
    }

    /** Reads the chunk straight from the file. Bobby's own `loadTag` says "nothing" for chunks from another Minecraft version, but that can still be your land. */
    private fun stored(pos: ChunkPos) = storage.read(pos)

    private fun lookUp(at: Long) {
        stored(ChunkPos(Protocol.x(at), Protocol.z(at))).handle { tag, error ->
            // Couldn't read it, so I don't know what's there. Leave it alone.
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
     * Call this on the client thread. [sections] runs on a worker thread. [time] is the chunk's time in seconds. [done] gets true
     * if the chunk was handled, or false if it was dropped.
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
                // Bobby's files are busy, probably loading what you see. Nothing is wrong with this chunk, so try again.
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

    /**
     * Here's what happens to each chunk, start to finish. Runs on a worker thread so it doesn't lag the game:
     * 1. Read what Bobby already has.
     * 2. Decide if I keep it, replace it or combine the two ([Rules]).
     * 3. Turn the server's message into sections ([ChunkReader]).
     * 4. If you've been there, put back the blocks the server hides ([KeepSeen]).
     * 5. Turn it into Bobby's format ([SavedChunk]) and give it to Bobby to save.
     * 6. Show it, if you can see that far and there's enough memory.
     *
     * If something can't be read or saved, this throws an error and leaves the chunk how it was, then tries a few more times.
     * Returns how new Bobby's copy is now, in seconds.
     */
    private fun save(pos: ChunkPos, at: Long, time: Long, sent: () -> Array<Section>): Long {
        written.get(30, TimeUnit.SECONDS)
        val started = System.nanoTime()
        val old = stored(pos).get(30, TimeUnit.SECONDS).orElse(null)
        val held = SavedChunk.held(old)
        val action = Rules.action(held, time, Settings.current.updateSeen)
        // Check this before unpacking the message, because unpacking is the slow part.
        if (action == Rules.Action.KEEP) {
            kept.incrementAndGet()
            return held.time
        }
        var sections = sent()
        var blockEntities = ListTag()
        if (action == Rules.Action.MERGE) {
            // Can't read Bobby's copy, so leave it alone.
            val mine = savedChunks.read(old!!) ?: return held.time.also { kept.incrementAndGet() }
            sections = KeepSeen.merge(sections, mine)
            blockEntities = SavedChunk.blockEntitiesStillThere(old, mine, sections, level.minSectionY)
            merged.incrementAndGet()
        }
        val tag = savedChunks.write(pos, sections, time, overSeen = action == Rules.Action.MERGE, blockEntities)
        // The real chunk loaded while I was working, or Bobby is saving it right now.
        if (closed || isReal(at)) return held.time
        storage.save(pos, tag)
        // Bobby saves on its own thread and doesn't tell me when it's done. Wait for it now and then so the work doesn't pile up.
        if (saved.incrementAndGet() % WRITTEN_EVERY == 0) {
            // I only wait here. One failed save must not stop the ones after it.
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

    /** Client thread, every tick: swaps in the newly saved chunks. Spends a few milliseconds at most. */
    fun show() {
        if (!roomToShow()) {
            // These are full chunks waiting in memory. I drop them now and read them from Bobby's files later.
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
            // The order matters: unloading removes the old light, and loading adds the new light. Unloading also cancels a load in progress.
            bobby.unload(x, z, false)
            bobby.load(x, z, chunk.get())
        }
        longestShow = maxOf(longestShow, System.nanoTime() - started)
    }

    private fun roomToShow() = MemoryGuard.game.level == MemoryGuard.Level.FINE

    /** Memory is fine again, so show the skipped chunks, a few at a time in case it runs low. Bobby loads anything that came into view since. */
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

        /** Makes one for [level], or gives the reason Bobby can't be used there. */
        fun of(level: ClientLevel): Result<Land> {
            val bobby = (level.chunkSource as? ClientChunkCacheExt)?.bobby_getFakeChunkManager()
                ?: return Result.failure(IllegalStateException("Bobby is switched off"))
            val storage = bobby.storage
                ?: return Result.failure(IllegalStateException("Bobby's \"dynamic multi-world\" setting is on, which this does not work with"))
            return Result.success(Land(level, bobby, storage))
        }
    }
}
