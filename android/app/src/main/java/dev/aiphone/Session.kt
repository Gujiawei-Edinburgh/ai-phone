package dev.aiphone

// Owned by the manager's main looper. Display and Activity lifecycle events
// deliberately have no transitions here.
enum class Phase { IDLE, STARTING, ACTIVE, STOPPING }

data class Mode(val video: Boolean, val offline: Boolean)

data class Session(
    val id: Long = 0,
    val phase: Phase = Phase.IDLE,
    val mode: Mode = Mode(false, false),
    val error: Int = 0,
    val front: Boolean = false
) {
    fun start(token: Long, mode: Mode) =
        if (phase == Phase.IDLE) Session(token, Phase.STARTING, mode) else this

    fun ready(token: Long) =
        if (token == id && phase == Phase.STARTING) copy(phase = Phase.ACTIVE) else this

    fun stop() = when (phase) {
        Phase.STARTING, Phase.ACTIVE -> copy(phase = Phase.STOPPING)
        else -> this
    }

    fun end(token: Long, reason: Int) =
        if (token == id && phase != Phase.IDLE) Session(error = reason) else this
}
