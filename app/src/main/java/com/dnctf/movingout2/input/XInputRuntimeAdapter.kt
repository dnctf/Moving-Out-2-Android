package com.dnctf.movingout2.input

/**
 * Runtime-facing contract for canonical controller states.
 *
 * This contract is deliberately XInput-shaped because the only implemented runtime adapter is
 * the project's MO2X shared-memory protocol consumed by its Wine x86_64 XInput DLL. It is not an
 * Android-global virtual gamepad API and does not claim SDL, Unity-native, or arbitrary Wine input
 * support. Session initialization/heartbeat supervision remains owned by WineSessionSupervisor.
 */
interface XInputRuntimeAdapter {
    val capabilities: RuntimeInputCapabilities

    fun packet(
        virtualState: ControllerState,
        physicalState: ControllerState = ControllerState(),
        merge: Boolean = true
    ): XInputPacket

    fun send(playerIndex: Int, state: ControllerState, connected: Boolean = true): Boolean

    fun sendCombined(
        playerIndex: Int,
        virtualState: ControllerState,
        physicalState: ControllerState,
        connected: Boolean = true
    ): Boolean

    fun disconnectPlayer(playerIndex: Int): Boolean
    fun neutralizeAllPlayers(): Boolean
    fun destroy()

    companion object {
        const val ADAPTER_ID = "mo2x-wine-xinput"
    }
}
