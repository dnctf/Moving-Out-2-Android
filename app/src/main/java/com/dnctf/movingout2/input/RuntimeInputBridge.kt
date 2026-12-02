package com.dnctf.movingout2.input

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class XInputPacket(
    val buttonsBitmask: Short = 0,
    val leftTrigger: Byte = 0,
    val rightTrigger: Byte = 0,
    val thumbLX: Short = 0,
    val thumbLY: Short = 0,
    val thumbRX: Short = 0,
    val thumbRY: Short = 0
) {
    fun serializeLittleEndian(): ByteArray = ByteBuffer.allocate(XInputTransport.PACKET_SIZE_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN).putShort(buttonsBitmask).put(leftTrigger).put(rightTrigger)
        .putShort(thumbLX).putShort(thumbLY).putShort(thumbRX).putShort(thumbRY).array()
}

enum class InputBridgeStatus { BRIDGE_READY_WAITING_RUNTIME, BRIDGE_CONNECTED, BRIDGE_UNSUPPORTED }

data class RuntimeInputCapabilities(
    val nativeSharedMemoryAvailable: Boolean,
    val transportInitialized: Boolean,
    val runtimeConnectionConfirmed: Boolean,
    val status: InputBridgeStatus,
    val adapterId: String = "mo2x-wine-xinput",
    val runtimeTarget: String = "Wine x86_64 XInput DLL (MO2X shared memory)",
    val detail: String = "Runtime input capability has not been probed."
)

class RuntimeInputBridge(
    private val transport: XInputTransport = NativeXInputTransport(),
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) : XInputRuntimeAdapter {
    @Volatile private var runtimeSessionActive = false
    @Volatile private var lastReaderHeartbeat = 0L
    @Volatile private var readerBaselineReady = false
    @Volatile private var lastReaderHeartbeatAtMs = 0L
    @Volatile var status = InputBridgeStatus.BRIDGE_UNSUPPORTED
        private set
    val capabilities: RuntimeInputCapabilities get() = RuntimeInputCapabilities(
        nativeSharedMemoryAvailable = transport.isNativeAvailable(),
        transportInitialized = transport.isInitialized(),
        runtimeConnectionConfirmed = status == InputBridgeStatus.BRIDGE_CONNECTED,
        status = status,
        adapterId = XInputRuntimeAdapter.ADAPTER_ID,
        runtimeTarget = "Wine x86_64 XInput DLL (MO2X shared memory)",
        detail = when (status) {
            InputBridgeStatus.BRIDGE_CONNECTED ->
                "Wine XInput DLL reader heartbeat is advancing; game input is not independently verified."
            InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME ->
                "MO2X shared memory is initialized; waiting for a fresh Wine XInput DLL reader heartbeat."
            InputBridgeStatus.BRIDGE_UNSUPPORTED ->
                if (!transport.isNativeAvailable()) {
                    "JNI shared-memory transport is unavailable; Android cannot inject a global virtual gamepad."
                } else {
                    "Native MO2X transport is not initialized for a supervised Wine session."
                }
        }
    )

    @Synchronized
    fun initialize(shmFilePath: String): Boolean {
        // Reinitialization starts disconnected even if this bridge represented an older session.
        runtimeSessionActive = false
        lastReaderHeartbeat = 0L
        val initialized = transport.init(shmFilePath)
        val baseline = if (initialized) transport.readReaderHeartbeat() else null
        readerBaselineReady = baseline != null
        lastReaderHeartbeat = baseline ?: 0L
        lastReaderHeartbeatAtMs = monotonicClockMs()
        updateStatus()
        return initialized
    }

    /**
     * Starts a fresh supervised runtime session. Snapshot the current counter so an old Wine
     * process heartbeat cannot make a newly launched session appear connected.
     * Callers must use process/reader evidence, never APK or shared-file presence.
     */
    @Synchronized
    fun beginRuntimeSession() {
        runtimeSessionActive = false
        val baseline = if (transport.isNativeAvailable() && transport.isInitialized()) {
            transport.readReaderHeartbeat()
        } else {
            null
        }
        readerBaselineReady = baseline != null
        lastReaderHeartbeat = baseline ?: 0L
        lastReaderHeartbeatAtMs = monotonicClockMs()
        updateStatus()
    }

    /** Ends the supervised session without allowing callers to fabricate reader connectivity. */
    @Synchronized
    fun endRuntimeSession() {
        runtimeSessionActive = false
        updateStatus()
    }

    /**
     * Promotes the bridge only after the Wine XInput DLL has actually read the MO2X mapping.
     * The DLL increments this shared counter from XInput entry points; process startup alone
     * intentionally leaves the status in BRIDGE_READY_WAITING_RUNTIME.
     */
    @Synchronized
    fun refreshRuntimeConnectionFromReader(): Boolean {
        if (!transport.isNativeAvailable() || !transport.isInitialized()) {
            runtimeSessionActive = false
            readerBaselineReady = false
            lastReaderHeartbeatAtMs = 0L
            updateStatus()
            return false
        }
        val heartbeat = transport.readReaderHeartbeat()
        if (heartbeat == null) {
            // A failed read invalidates previous connection evidence. Require a fresh
            // baseline and then a subsequent counter change before reconnecting.
            runtimeSessionActive = false
            readerBaselineReady = false
            lastReaderHeartbeatAtMs = 0L
            updateStatus()
            return false
        }
        val nowMs = monotonicClockMs()
        if (!readerBaselineReady) {
            // The first successful sample after a missing baseline is not proof of activity.
            lastReaderHeartbeat = heartbeat
            lastReaderHeartbeatAtMs = nowMs
            readerBaselineReady = true
            runtimeSessionActive = false
            updateStatus()
            return false
        }
        if (heartbeat != lastReaderHeartbeat) {
            lastReaderHeartbeat = heartbeat
            lastReaderHeartbeatAtMs = nowMs
            runtimeSessionActive = heartbeat != 0L
        } else if (heartbeat == 0L || isHeartbeatStale(nowMs)) {
            // A non-zero counter proves only a past read. If it stops advancing, drop the
            // connected claim rather than retaining stale evidence for the rest of the process.
            runtimeSessionActive = false
        }
        updateStatus()
        return status == InputBridgeStatus.BRIDGE_CONNECTED
    }

    override fun packet(virtualState: ControllerState, physicalState: ControllerState = ControllerState(), merge: Boolean = true): XInputPacket {
        val state = if (merge) {
            val left = dominantStick(virtualState.leftX, virtualState.leftY, physicalState.leftX, physicalState.leftY)
            val right = dominantStick(virtualState.rightX, virtualState.rightY, physicalState.rightX, physicalState.rightY)
            ControllerState(
                buttons = virtualState.buttons + physicalState.buttons,
                leftX = left.first, leftY = left.second,
                rightX = right.first, rightY = right.second,
                leftTrigger = maxTrigger(virtualState.leftTrigger, physicalState.leftTrigger),
                rightTrigger = maxTrigger(virtualState.rightTrigger, physicalState.rightTrigger)
            )
        } else virtualState
        val buttonMap = mapOf(
            ControllerButton.UP to 0x0001, ControllerButton.DOWN to 0x0002,
            ControllerButton.LEFT to 0x0004, ControllerButton.RIGHT to 0x0008,
            ControllerButton.START to 0x0010, ControllerButton.BACK to 0x0020,
            ControllerButton.L3 to 0x0040, ControllerButton.R3 to 0x0080,
            ControllerButton.LB to 0x0100, ControllerButton.RB to 0x0200,
            ControllerButton.A to 0x1000, ControllerButton.B to 0x2000,
            ControllerButton.X to 0x4000, ControllerButton.Y to 0x8000
        )
        var bits = 0
        state.buttons.forEach { bits = bits or (buttonMap[it] ?: 0) }
        return XInputPacket(
            bits.toShort(),
            triggerByte(if (ControllerButton.LT in state.buttons) 1f else state.leftTrigger),
            triggerByte(if (ControllerButton.RT in state.buttons) 1f else state.rightTrigger),
            axisShort(state.leftX), axisShort(-state.leftY), axisShort(state.rightX), axisShort(-state.rightY)
        )
    }

    override fun send(playerIndex: Int, state: ControllerState, connected: Boolean = true): Boolean =
        transport.writePacket(playerIndex, connected, packet(state, merge = false).serializeLittleEndian())

    override fun sendCombined(playerIndex: Int, virtualState: ControllerState, physicalState: ControllerState, connected: Boolean = true): Boolean =
        transport.writePacket(playerIndex, connected, packet(virtualState, physicalState, merge = true).serializeLittleEndian())

    override fun disconnectPlayer(playerIndex: Int): Boolean =
        transport.writePacket(playerIndex, false, ByteArray(XInputTransport.PACKET_SIZE_BYTES))

    /** Idempotent teardown: an already-destroyed bridge is neutralized successfully. */
    override fun neutralizeAllPlayers(): Boolean {
        if (!transport.isInitialized()) return true
        var success = true
        for (player in 0 until XInputTransport.MAX_PLAYERS) {
            val disconnected = runCatching { disconnectPlayer(player) }.getOrDefault(false)
            success = disconnected && success
        }
        return success
    }

    @Synchronized
    override fun destroy() {
        transport.destroy()
        runtimeSessionActive = false
        lastReaderHeartbeat = 0L
        readerBaselineReady = false
        lastReaderHeartbeatAtMs = 0L
        status = InputBridgeStatus.BRIDGE_UNSUPPORTED
    }

    private fun isHeartbeatStale(nowMs: Long): Boolean =
        nowMs < lastReaderHeartbeatAtMs ||
            nowMs - lastReaderHeartbeatAtMs > READER_HEARTBEAT_STALE_TIMEOUT_MS
    fun isNativeAvailable() = transport.isNativeAvailable()
    fun isInitialized() = transport.isInitialized()

    private fun updateStatus() {
        status = when {
            runtimeSessionActive && transport.isNativeAvailable() && transport.isInitialized() -> InputBridgeStatus.BRIDGE_CONNECTED
            transport.isNativeAvailable() && transport.isInitialized() -> InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME
            else -> InputBridgeStatus.BRIDGE_UNSUPPORTED
        }
    }

    companion object {
        const val READER_HEARTBEAT_STALE_TIMEOUT_MS = 1_500L

        /** Select one coherent 2D stick vector; virtual input wins equal-magnitude ties. */
        private fun dominantStick(vx: Float, vy: Float, px: Float, py: Float): Pair<Float, Float> {
            val virtual = safeAxis(vx) to safeAxis(vy)
            val physical = safeAxis(px) to safeAxis(py)
            val virtualMagnitude = virtual.first * virtual.first + virtual.second * virtual.second
            val physicalMagnitude = physical.first * physical.first + physical.second * physical.second
            return if (physicalMagnitude > virtualMagnitude) physical else virtual
        }
        private fun safeAxis(value: Float) = if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
        private fun safeTrigger(value: Float) = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        private fun maxTrigger(a: Float, b: Float) = maxOf(safeTrigger(a), safeTrigger(b))
        fun axisShort(value: Float): Short {
            val n = if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
            return if (n <= -1f) (-32768).toShort() else (n * 32767f).toInt().coerceIn(-32767, 32767).toShort()
        }
        fun triggerByte(value: Float) = ((if (value.isFinite()) value.coerceIn(0f, 1f) else 0f) * 255f).toInt().toByte()
        fun encodeXInputPacket(buttons: Short, leftTrigger: Byte, rightTrigger: Byte,
            thumbLX: Short, thumbLY: Short, thumbRX: Short, thumbRY: Short): ByteArray =
            XInputPacket(buttons, leftTrigger, rightTrigger, thumbLX, thumbLY, thumbRX, thumbRY).serializeLittleEndian()
    }
}
