package com.skystormer.bobbyserverside

/**
 * Decides what happens when the server sends a chunk and Bobby already has something there:
 * - never been there? Replace it;
 * - been there? Only update it if the server's copy is newer, and keep the blocks the server hides;
 * - can't read it? Leave it alone.
 */
object Rules {
    enum class Action {
        /** Leave Bobby's chunk as it is. */
        KEEP,

        /** Replace it with the server's chunk. */
        REPLACE,

        /** Use the server's chunk, but keep the blocks you saw that the server seems to hide ([KeepSeen]). */
        MERGE,
    }

    /** [sentTime] is the time of the server's copy, in seconds. [updateSeen] is the setting for updating chunks you explored. */
    fun action(held: Held, sentTime: Long, updateSeen: Boolean): Action = when (held.origin) {
        Origin.NOTHING, Origin.BLUEMAP -> Action.REPLACE
        // You haven't been here, so whichever copy is newer wins.
        Origin.SERVER -> if (sentTime < held.time) Action.KEEP else Action.REPLACE
        // Part of this chunk is yours ([KeepSeen]). If I replaced the whole thing, you'd lose that part on the next update.
        Origin.SERVER_OVER_SEEN -> if (!updateSeen || sentTime < held.time) Action.KEEP else Action.MERGE
        // You've been here. If the server's copy is older, it would undo changes you already saw, so I keep yours.
        Origin.SEEN -> if (!updateSeen || sentTime <= held.time) Action.KEEP else Action.MERGE
        Origin.SEEN_OTHER_VERSION -> Action.KEEP
    }
}
