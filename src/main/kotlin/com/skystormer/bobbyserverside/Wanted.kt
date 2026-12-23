package com.skystormer.bobbyserverside

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.function.LongPredicate
import kotlin.math.abs

/**
 * Keeps track of which chunks to ask the server for. Nearest first, and again if the server says one changed. The server only
 * remembers the last list I sent, so every list has to have everything I still want.
 * Client thread only. Positions are packed like in [Protocol.pack].
 */
class Wanted {
    /** The time of Bobby's copy of each chunk. No entry means I haven't looked yet. */
    private val held = Long2LongOpenHashMap()
    private val lookingUp = LongOpenHashSet()

    /** Done: the server answered, and nothing has changed since. */
    private val settled = LongOpenHashSet()

    /** Received and being saved now. */
    private val saving = LongOpenHashSet()

    /** These changed on the server after I asked. What I get may be the old version, so I ask once more. */
    private val changedMeanwhile = LongOpenHashSet()

    /**
     * The server sent these, but they didn't get saved. The server thinks I have them and would just say "you're up to date",
     * so I ask again like I have nothing.
     */
    private val lost = LongOpenHashSet()

    /** The ones in [waiting] that I asked for as if I had nothing. */
    private val askedAsNothing = LongOpenHashSet()

    /** Asked for, no answer yet. */
    private val waiting = LongOpenHashSet()
    private val failures = Long2LongOpenHashMap()

    private var lastAsked = 0
    private var sinceAsked = Int.MAX_VALUE / 2

    val waitingFor: Int get() = waiting.size
    val done: Int get() = settled.size

    class Next(val lookUp: LongArray, val chunks: LongArray, val times: LongArray)

    /**
     * Runs every tick. Returns what to look up in Bobby and what to ask for, or null if it's not time yet. Asks once a second, or
     * four times a second if nearly all of the last list was answered. LOD Server Support's own client does the same.
     */
    fun next(centreX: Int, centreZ: Int, distance: Int, skip: (Long) -> Boolean): Next? {
        sinceAsked++
        val soon = sinceAsked >= FAST_TICKS && waiting.size <= lastAsked / 20
        if (!soon && sinceAsked < SLOW_TICKS) return null
        val lookUp = LongArrayList()
        val chunks = LongArrayList()
        val times = LongArrayList()
        nearestFirst(centreX, centreZ, distance) { at ->
            when {
                settled.contains(at) || saving.contains(at) || skip(at) -> {}
                held.containsKey(at) -> {
                    chunks.add(at)
                    times.add(if (lost.contains(at)) 0L else held.get(at))
                }
                lookingUp.size < MAX_LOOKING_UP && lookingUp.add(at) -> lookUp.add(at)
            }
            chunks.size < Protocol.MAX_ASKED
        }
        sinceAsked = 0
        lastAsked = chunks.size
        waiting.clear()
        waiting.addAll(chunks)
        askedAsNothing.clear()
        for (i in chunks.indices) if (times.getLong(i) == 0L) askedAsNothing.add(chunks.getLong(i))
        return Next(lookUp.toLongArray(), chunks.toLongArray(), times.toLongArray())
    }

    /** How many entries I remember in total. */
    val remembered: Int get() = held.size + settled.size + failures.size + lost.size + changedMeanwhile.size

    private var forgotAtX = Int.MIN_VALUE
    private var forgotAtZ = Int.MIN_VALUE

    /**
     * Forgets chunks further than [distance] away. Otherwise the lists would keep growing as you travel. If you come back, they are
     * looked up again. Only runs after you move [FORGET_EVERY] chunks; returns false if it didn't run.
     */
    fun forgetFar(centreX: Int, centreZ: Int, distance: Int): Boolean {
        fun away(x: Int, z: Int) = maxOf(abs(x.toLong() - centreX), abs(z.toLong() - centreZ))
        if (away(forgotAtX, forgotAtZ) < FORGET_EVERY) return false
        forgotAtX = centreX
        forgotAtZ = centreZ
        val far = LongPredicate { away(Protocol.x(it), Protocol.z(it)) > distance }
        held.keys.removeIf(far)
        settled.removeIf(far)
        failures.keys.removeIf(far)
        changedMeanwhile.removeIf(far)
        // Don't forget the lost ones. The server remembers what it sent until you leave, so it would never send them again.
        // There are only a few: just the ones that failed.
        return true
    }

    /** I looked in Bobby: its copy is from [time]. If [keep] is true, don't touch it. */
    fun lookedUp(at: Long, time: Long, keep: Boolean) {
        lookingUp.remove(at)
        held.put(at, time)
        if (keep) settled.add(at)
    }

    /** Look at all of Bobby's chunks again, because a setting changed. */
    fun lookAgain() {
        held.clear()
        settled.clear()
        failures.clear()
    }

    /** Same as [lookAgain], for one chunk. */
    fun lookAgain(at: Long) {
        held.remove(at)
        settled.remove(at)
    }

    /** Returns false if another copy of this chunk is being saved right now. Then I ask for it again later. */
    fun arrived(at: Long): Boolean {
        waiting.remove(at)
        if (saving.add(at)) return true
        changedMeanwhile.add(at)
        lost.add(at)
        return false
    }

    /** The chunk was saved or left alone, and Bobby's copy is now from [time]. Null means saving failed. */
    fun saved(at: Long, time: Long?) {
        saving.remove(at)
        val again = changedMeanwhile.remove(at)
        if (time != null) {
            held.put(at, time)
            failures.remove(at)
            // If a second copy arrived in the meantime, that one wasn't saved, so it still counts as lost.
            if (!again) lost.remove(at)
        } else {
            lost.add(at)
            settled.remove(at)
            if (failures.addTo(at, 1L) + 1L < MAX_TRIES) return
        }
        if (!again) settled.add(at)
    }

    /** I received it but had to drop it (busy or low on memory), so ask for it again. */
    fun notSaved(at: Long) {
        waiting.remove(at)
        saving.remove(at)
        lost.add(at)
        settled.remove(at)
    }

    /** I told the server to stop sending for now. */
    fun withdraw() {
        waiting.clear()
        lastAsked = 0
    }

    /** The server has nothing to send: my copy is up to date, or the chunk doesn't exist. */
    fun answered(at: Long) {
        waiting.remove(at)
        // If I asked twice, the server may say "already delivered" before the chunk is saved, or after saving failed. Ignore that.
        if (saving.contains(at) || (lost.contains(at) && !askedAsNothing.contains(at))) return
        lost.remove(at)
        if (!changedMeanwhile.remove(at)) settled.add(at)
    }

    fun changed(at: Long) {
        if (saving.contains(at) || waiting.contains(at)) changedMeanwhile.add(at)
        settled.remove(at)
        failures.remove(at)
    }

    /** You had the real chunk until [time]. Bobby saves that one itself. */
    fun leftRealChunk(at: Long, time: Long) {
        held.put(at, time)
        waiting.remove(at)
        settled.add(at)
    }

    companion object {
        const val FAST_TICKS = 5
        const val SLOW_TICKS = 20
        const val MAX_LOOKING_UP = 2048
        const val MAX_TRIES = 3L
        const val FORGET_EVERY = 8

        /** Goes through the chunks around a chunk, ring by ring, up to [distance] away. Stops when [visit] returns false. */
        inline fun nearestFirst(centreX: Int, centreZ: Int, distance: Int, visit: (Long) -> Boolean) {
            if (!visit(Protocol.pack(centreX, centreZ))) return
            for (ring in 1..distance) for (i in -ring until ring) {
                if (!visit(Protocol.pack(centreX + i, centreZ - ring))) return
                if (!visit(Protocol.pack(centreX + ring, centreZ + i))) return
                if (!visit(Protocol.pack(centreX - i, centreZ + ring))) return
                if (!visit(Protocol.pack(centreX - ring, centreZ - i))) return
            }
        }
    }
}
