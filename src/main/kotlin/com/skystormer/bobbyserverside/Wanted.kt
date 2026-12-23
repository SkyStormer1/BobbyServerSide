package com.skystormer.bobbyserverside

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.function.LongPredicate
import kotlin.math.abs

/**
 * Which chunks around you to ask the server for: the nearest first, each until it is answered, and again once the
 * server says it changed. The server only remembers the last list asked for, so every list has all that is still
 * wanted. Client thread only. Positions as in [Protocol.pack].
 */
class Wanted {
    /** When what Bobby has of a chunk is from, once looked up; no entry before that. */
    private val held = Long2LongOpenHashMap()
    private val lookingUp = LongOpenHashSet()

    /** Answered, and not changed since. */
    private val settled = LongOpenHashSet()

    /** Sent and being saved. */
    private val saving = LongOpenHashSet()

    /** Changed on the server since it was asked for: what comes may be from before that, so it is asked for once more. */
    private val changedMeanwhile = LongOpenHashSet()

    /**
     * Sent, but not saved. The server takes it as delivered and would answer that ours is up to date, unless it is
     * asked for as if we had nothing.
     */
    private val lost = LongOpenHashSet()

    /** Of [waiting], those asked for as if we had nothing. */
    private val askedAsNothing = LongOpenHashSet()

    /** Asked for and not answered yet. */
    private val waiting = LongOpenHashSet()
    private val failures = Long2LongOpenHashMap()

    private var lastAsked = 0
    private var sinceAsked = Int.MAX_VALUE / 2

    val waitingFor: Int get() = waiting.size
    val done: Int get() = settled.size

    class Next(val lookUp: LongArray, val chunks: LongArray, val times: LongArray)

    /**
     * Every tick: what to look up in Bobby and what to ask for, or null when it is not time. Asked for once a second,
     * or four times when nearly all of the last list was answered, as LOD Server Support's own client does.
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

    /** How much is remembered, of all chunks together. */
    val remembered: Int get() = held.size + settled.size + failures.size + lost.size + changedMeanwhile.size

    private var forgotAtX = Int.MIN_VALUE
    private var forgotAtZ = Int.MIN_VALUE

    /**
     * Lets go of what is known of chunks further than [distance] away, or it would grow for as long as you travel: they
     * are looked up again when you come back. Done once you have moved [FORGET_EVERY] chunks; false when it was not.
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
        // The server remembers what it sent for as long as you are on, so what of it was lost must not be forgotten here;
        // there are only ever as many as did not go well.
        return true
    }

    /** Bobby was looked at: what it has is from [time], and with [keep] it is not to be touched. */
    fun lookedUp(at: Long, time: Long, keep: Boolean) {
        lookingUp.remove(at)
        held.put(at, time)
        if (keep) settled.add(at)
    }

    /** Bobby's chunks are to be looked at afresh, as the rules changed. */
    fun lookAgain() {
        held.clear()
        settled.clear()
        failures.clear()
    }

    /** As [lookAgain], for one chunk. */
    fun lookAgain(at: Long) {
        held.remove(at)
        settled.remove(at)
    }

    /** False when it is not to be saved now, as another copy of it is being saved: then it is asked for again. */
    fun arrived(at: Long): Boolean {
        waiting.remove(at)
        if (saving.add(at)) return true
        changedMeanwhile.add(at)
        lost.add(at)
        return false
    }

    /** What arrived was saved (or left alone), and Bobby's is from [time] now; null when that failed. */
    fun saved(at: Long, time: Long?) {
        saving.remove(at)
        val again = changedMeanwhile.remove(at)
        if (time != null) {
            held.put(at, time)
            failures.remove(at)
            // Not when a second copy came meanwhile: that one was not saved.
            if (!again) lost.remove(at)
        } else {
            lost.add(at)
            settled.remove(at)
            if (failures.addTo(at, 1L) + 1L < MAX_TRIES) return
        }
        if (!again) settled.add(at)
    }

    /** It was sent but let go of, through no fault of its own, so it is asked for again. */
    fun notSaved(at: Long) {
        waiting.remove(at)
        saving.remove(at)
        lost.add(at)
        settled.remove(at)
    }

    /** The server was told to send nothing more for now. */
    fun withdraw() {
        waiting.clear()
        lastAsked = 0
    }

    /** The server has nothing to send for it: ours is up to date, or there is no such chunk. */
    fun answered(at: Long) {
        waiting.remove(at)
        // Asked for again while it was on its way, the server answers that it was delivered: that is not known yet, or not true.
        if (saving.contains(at) || (lost.contains(at) && !askedAsNothing.contains(at))) return
        lost.remove(at)
        if (!changedMeanwhile.remove(at)) settled.add(at)
    }

    fun changed(at: Long) {
        if (saving.contains(at) || waiting.contains(at)) changedMeanwhile.add(at)
        settled.remove(at)
        failures.remove(at)
    }

    /** You had the real chunk until [time], and Bobby saves that itself. */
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

        /** Calls [visit] for the square of [distance] chunks around a chunk, ring by ring, until it says false. */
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
