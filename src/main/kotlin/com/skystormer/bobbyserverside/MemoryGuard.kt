package com.skystormer.bobbyserverside

import net.minecraft.client.Minecraft
import java.util.Locale

/**
 * How close the game is to running out of memory, as Sky's Map Exposer measures it (its `MemoryGuard`). At
 * [Level.CLOSE] chunks are still saved but no more are shown, as each one shown stays in memory; at [Level.LOW]
 * none are asked for either.
 *
 * What is in use at one moment counts rubbish Java has not cleared yet, so it is the least in use over the last
 * few seconds ([BUCKET_MS]) that is judged: about what is left after a clear-out.
 */
class MemoryGuard(
    /** The share of the memory the game may have that is in use, 0 to 1. */
    private val used: () -> Double = { Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()).toDouble() / it.maxMemory() } },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    enum class Level { FINE, CLOSE, LOW }

    @Volatile
    var level = Level.FINE
        private set

    private var bucketAt = 0L
    private var started = false
    private var least = 1.0
    private var leastBefore: Double? = null

    @Volatile
    private var lowUntil: Long? = null

    /** Something ran out of memory altogether: low from now on, without waiting to measure it. Any thread. */
    fun ranOut() {
        lowUntil = clock() + RAN_OUT_MS
        level = Level.LOW
    }

    /** Client thread, each tick. */
    fun tick() {
        val now = clock()
        if (!started) {
            started = true
            bucketAt = now
        }
        least = minOf(least, used())
        if (now - bucketAt < BUCKET_MS) return
        val lasting = minOf(least, leastBefore ?: least)
        leastBefore = least
        least = 1.0
        bucketAt = now
        if (lowUntil?.let { now < it } == true) return
        lowUntil = null
        level = judge(level, lasting)
    }

    companion object {
        const val CLOSE_AT = 0.80
        const val CLOSE_UNTIL = 0.75
        const val LOW_AT = 0.90
        const val LOW_UNTIL = 0.80
        const val BUCKET_MS = 3_000L
        const val RAN_OUT_MS = 30_000L

        /** The level [lasting] memory use means, coming from [now]: each is left further down than it is reached, so it does not flicker. */
        fun judge(now: Level, lasting: Double): Level = when {
            lasting >= LOW_AT || (now == Level.LOW && lasting >= LOW_UNTIL) -> Level.LOW
            lasting >= CLOSE_AT || (now != Level.FINE && lasting >= CLOSE_UNTIL) -> Level.CLOSE
            else -> Level.FINE
        }

        val game = MemoryGuard()
        private val warnings = Seldom()

        /** Client thread, each tick: measures, and with [say] says so in chat, once in a good while. */
        fun tickGame(say: Boolean) {
            game.tick()
            if (!say || game.level == Level.FINE || !warnings.now(System.nanoTime() / 1_000_000L)) return
            val text = "${describe()} Your render distance is ${renderDistance()}: ${lower(renderDistance())} would need about half as much. " +
                "/bobbyserver says how it is going."
            Log.warn("{}", text)
            BobbyServerSide.say(text)
        }

        /** What it means for the land coming in, or null when there is room. */
        fun describe(): String? = when (game.level) {
            Level.FINE -> null
            Level.CLOSE -> "Minecraft is getting low on memory (${inUse()}). Land is still saved, but no more of it is shown until there is room."
            Level.LOW -> "Minecraft is almost out of memory (${inUse()}). No more land is asked for or shown until there is room."
        }

        /** A render distance with about half the chunks of [distance]. */
        fun lower(distance: Int): Int = (distance * 7 / 10).coerceAtLeast(2)

        private fun renderDistance() = Minecraft.getInstance().options.renderDistance().get()

        private fun inUse(): String = Runtime.getRuntime().let { "%.1f of %.1f GB in use".format(Locale.ROOT, (it.totalMemory() - it.freeMemory()) / GB, it.maxMemory() / GB) }
        private const val GB = 1073741824.0
    }
}

/** Lets something be said once, and not again for [everyMs], whatever happens meanwhile. */
class Seldom(private val everyMs: Long = 60 * 60_000L) {
    private var last: Long? = null

    fun now(now: Long): Boolean {
        if (last?.let { now - it < everyMs } == true) return false
        last = now
        return true
    }
}
