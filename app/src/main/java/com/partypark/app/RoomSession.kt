package com.partypark.app

/** The open room, so the home screen can show it while the room stays alive. */
object RoomSession {
    var active = false
    var minimized = false
    var roomName = ""
    var title = ""
    var positionMs = 0L
    var durationMs = 0L
    var playing = false

    var onChange: (() -> Unit)? = null
    var onToggle: (() -> Unit)? = null
    var onNext: (() -> Unit)? = null
    var onPrevious: (() -> Unit)? = null
    var onLeave: (() -> Unit)? = null
    var onAppBackground: (() -> Unit)? = null
    var onAppForeground: (() -> Unit)? = null

    fun publish() {
        onChange?.invoke()
    }

    fun clear() {
        active = false
        minimized = false
        roomName = ""
        title = ""
        positionMs = 0L
        durationMs = 0L
        playing = false
        onToggle = null
        onNext = null
        onPrevious = null
        onLeave = null
        onAppBackground = null
        onAppForeground = null
        publish()
    }

    fun clockText(): String {
        fun part(ms: Long): String {
            val total = (ms / 1000).coerceAtLeast(0)
            val hours = total / 3600
            val minutes = (total % 3600) / 60
            val seconds = total % 60
            return if (hours > 0) String.format("%d:%02d:%02d", hours, minutes, seconds)
            else String.format("%d:%02d", minutes, seconds)
        }
        return "${part(positionMs)} / ${part(durationMs)}"
    }
}

/** Counts visible activities so leaving the app is not the same as opening Home. */
object AppForeground {
    private var started = 0
    private var inBackground = false

    fun start() {
        val wasEmpty = started == 0
        started++
        if (wasEmpty && inBackground) {
            inBackground = false
            RoomSession.onAppForeground?.invoke()
        }
    }

    fun stop() {
        started = (started - 1).coerceAtLeast(0)
        if (started == 0 && !inBackground) {
            inBackground = true
            RoomSession.onAppBackground?.invoke()
        }
    }

    fun visible(): Boolean = started > 0
}
