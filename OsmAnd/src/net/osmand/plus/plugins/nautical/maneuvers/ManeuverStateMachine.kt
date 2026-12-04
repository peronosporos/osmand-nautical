package net.osmand.plus.plugins.nautical.maneuvers

interface ManeuverStateMachine {
    enum class State {
        ARMED,
        EXECUTING,
        COMPLETED,
        ABORTED
    }

    val currentState: State

    fun transitionToArmed()
    fun transitionToExecuting()
    fun transitionToCompleted()
    fun transitionToAborted(reason: String? = null)
}
