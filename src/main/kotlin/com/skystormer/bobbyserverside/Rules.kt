package com.skystormer.bobbyserverside

/** What becomes of a chunk the server sent, given what Bobby has there. */
object Rules {
    enum class Action {
        /** Bobby's stays as it is. */
        KEEP,

        /** The server's takes its place, whole. */
        REPLACE,

        /** The server's takes its place, but for what you saw there that the server seems to hide ([KeepSeen]). */
        MERGE,
    }

    /** [sentTime] is the second the server's copy is from; [updateSeen] whether chunks you saw may be updated at all. */
    fun action(held: Held, sentTime: Long, updateSeen: Boolean): Action = when (held.origin) {
        Origin.NOTHING, Origin.BLUEMAP -> Action.REPLACE
        Origin.SERVER -> if (sentTime < held.time) Action.KEEP else Action.REPLACE
        Origin.SERVER_OVER_SEEN -> if (!updateSeen || sentTime < held.time) Action.KEEP else Action.MERGE
        Origin.SEEN -> if (!updateSeen || sentTime <= held.time) Action.KEEP else Action.MERGE
        Origin.SEEN_OTHER_VERSION -> Action.KEEP
    }
}
