package com.skystormer.bobbyserverside

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet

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
    private val changedWhileSaving = LongOpenHashSet()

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
                    times.add(held.get(at))
                }
                lookingUp.size < MAX_LOOKING_UP && lookingUp.add(at) -> lookUp.add(at)
            }
            chunks.size < Protocol.MAX_ASKED
        }
        sinceAsked = 0
        lastAsked = chunks.size
        waiting.clear()
        waiting.addAll(chunks)
        return Next(lookUp.toLongArray(), chunks.toLongArray(), times.toLongArray())
    }

    /** Bobby was looked at: what it has is from [time], and with [keep] it is not to be touched. */
    fun lookedUp(at: Long, time: Long, keep: Boolean) {
        lookingUp.remove(at)
        held.put(at, time)
        if (keep) settled.add(at)
    }

    /** False when it is not to be saved: another copy of it is being saved right now. */
    fun arrived(at: Long): Boolean {
        waiting.remove(at)
        if (!saving.add(at)) {
            changedWhileSaving.add(at)
            return false
        }
        return true
    }

    /** What arrived was saved (or left alone), and Bobby's is from [time] now; null when that failed. */
    fun saved(at: Long, time: Long?) {
        saving.remove(at)
        val again = changedWhileSaving.remove(at)
        if (time != null) {
            held.put(at, time)
            failures.remove(at)
        } else if (failures.addTo(at, 1L) + 1L < MAX_TRIES) return
        if (!again) settled.add(at)
    }

    /** It could not be saved through no fault of its own, so it is asked for again. */
    fun notSaved(at: Long) {
        saving.remove(at)
        changedWhileSaving.remove(at)
    }

    /** The server was told to send nothing more for now. */
    fun withdraw() {
        waiting.clear()
        lastAsked = 0
    }

    /** The server has nothing to send for it: ours is up to date, or there is no such chunk. */
    fun answered(at: Long) {
        waiting.remove(at)
        settled.add(at)
    }

    fun changed(at: Long) {
        if (saving.contains(at)) changedWhileSaving.add(at)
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
