package com.dnctf.movingout2.input

import org.junit.Assert.*
import org.junit.Test

class RuntimeInputBridgeTest {
    private class FakeClock(var nowMs: Long = 1_000L) {
        fun advanceBy(deltaMs: Long) { nowMs += deltaMs }
    }

    private class FakeTransport : XInputTransport {
        var initialized = false
        var lastPlayer = -1
        var lastConnected = false
        var lastPacket = byteArrayOf()
        var disconnectFailures = mutableSetOf<Int>()
        var readerHeartbeat: Long? = 0L
        var nativeAvailable = true
        override fun init(shmFilePath: String) = (shmFilePath.isNotBlank()).also { initialized = it }
        override fun writePacket(playerIndex: Int, connected: Boolean, packet: ByteArray): Boolean {
            lastPlayer = playerIndex; lastConnected = connected; lastPacket = packet.copyOf()
            return initialized && playerIndex !in disconnectFailures
        }
        override fun destroy() { initialized = false }
        override fun isNativeAvailable() = nativeAvailable
        override fun isInitialized() = initialized
        override fun readReaderHeartbeat() = readerHeartbeat
    }

    @Test fun xInputSerializationIsLittleEndianAndFixedSize() {
        val bytes = RuntimeInputBridge.encodeXInputPacket(0x1234.toShort(), 0x56, 0x78,
            0x1234, (-32768).toShort(), 0x7fff, 0)
        assertEquals(12, bytes.size)
        assertArrayEquals(byteArrayOf(0x34,0x12,0x56,0x78,0x34,0x12,0x00,0x80.toByte(),0xff.toByte(),0x7f,0x00,0x00), bytes)
    }
    @Test fun signedAxesAndUnsignedTriggerConversionsCoverEndpoints() {
        assertEquals((-32768).toShort(), RuntimeInputBridge.axisShort(-1f))
        assertEquals(32767.toShort(), RuntimeInputBridge.axisShort(1f))
        assertEquals(0.toShort(), RuntimeInputBridge.axisShort(Float.NaN))
        assertEquals(0.toByte(), RuntimeInputBridge.triggerByte(0f))
        assertEquals(127.toByte(), RuntimeInputBridge.triggerByte(.5f))
        assertEquals(255.toByte(), RuntimeInputBridge.triggerByte(1f))
    }
    @Test fun mergedVirtualAndPhysicalStateUsesButtonUnionAndDominantStickVector() {
        val bridge = RuntimeInputBridge(FakeTransport())
        val v = ControllerState(buttons=setOf(ControllerButton.A), leftX=.25f, leftTrigger=.3f)
        val p = ControllerState(buttons=setOf(ControllerButton.B), leftX=-.8f, rightY=.5f, rightTrigger=.7f)
        val packet = bridge.packet(v,p)
        assertEquals(0x3000.toShort(), packet.buttonsBitmask)
        assertEquals(RuntimeInputBridge.axisShort(-.8f), packet.thumbLX)
        assertEquals(RuntimeInputBridge.axisShort(-.5f), packet.thumbRY)
        assertEquals(178.toByte(), packet.rightTrigger)
    }

    @Test fun dominantStickMergeNeverCombinesAxesFromDifferentSources() {
        val bridge = RuntimeInputBridge(FakeTransport())
        val touch = ControllerState(leftX=.35f, leftY=0f)
        val physical = ControllerState(leftX=0f, leftY=.9f)
        val packet = bridge.packet(touch, physical)
        assertEquals(0.toShort(), packet.thumbLX)
        assertEquals(RuntimeInputBridge.axisShort(-.9f), packet.thumbLY)
    }

    @Test fun equalMagnitudeStickMergePrefersVirtualSourceDeterministically() {
        val bridge = RuntimeInputBridge(FakeTransport())
        val touch = ControllerState(leftX=.6f, leftY=0f)
        val physical = ControllerState(leftX=0f, leftY=.6f)
        val packet = bridge.packet(touch, physical)
        assertEquals(RuntimeInputBridge.axisShort(.6f), packet.thumbLX)
        assertEquals(0.toShort(), packet.thumbLY)
    }

    @Test fun invalidMergedAxesAndTriggersAreNeutralizedBeforeSerialization() {
        val bridge = RuntimeInputBridge(FakeTransport())
        val touch = ControllerState(leftX=Float.NaN, leftY=Float.POSITIVE_INFINITY, leftTrigger=Float.NaN)
        val physical = ControllerState(leftX=.4f, leftY=0f, leftTrigger=.7f)
        val packet = bridge.packet(touch, physical)
        assertEquals(RuntimeInputBridge.axisShort(.4f), packet.thumbLX)
        assertEquals(0.toShort(), packet.thumbLY)
        assertEquals(178.toByte(), packet.leftTrigger)
    }
    @Test fun adapterCapabilitiesIdentifyTheOnlyImplementedRuntimePath() {
        val unavailable = FakeTransport().apply { nativeAvailable = false }
        val adapter: XInputRuntimeAdapter = RuntimeInputBridge(unavailable)
        val capabilities = adapter.capabilities

        assertEquals("mo2x-wine-xinput", capabilities.adapterId)
        assertEquals("Wine x86_64 XInput DLL (MO2X shared memory)", capabilities.runtimeTarget)
        assertEquals(InputBridgeStatus.BRIDGE_UNSUPPORTED, capabilities.status)
        assertFalse(capabilities.nativeSharedMemoryAvailable)
        assertFalse(capabilities.runtimeConnectionConfirmed)
        assertTrue(capabilities.detail.contains("Android cannot inject a global virtual gamepad"))
    }

    @Test fun bridgeStatusNeverClaimsRuntimeConnectedWithoutTransport() {
        val fake = FakeTransport()
        val bridge = RuntimeInputBridge(fake)
        assertEquals(InputBridgeStatus.BRIDGE_UNSUPPORTED, bridge.status)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
        assertTrue(bridge.capabilities.nativeSharedMemoryAvailable)
        assertTrue(bridge.capabilities.transportInitialized)
        assertFalse(bridge.capabilities.runtimeConnectionConfirmed)
        fake.readerHeartbeat = 1L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)
        bridge.destroy()
        assertEquals(InputBridgeStatus.BRIDGE_UNSUPPORTED, bridge.status)
    }
    @Test fun bridgeConnectsOnlyAfterWineXInputReaderHeartbeatAdvances() {
        val fake = FakeTransport()
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
        assertFalse(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)

        fake.readerHeartbeat = 1L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)
        assertTrue(bridge.capabilities.runtimeConnectionConfirmed)

        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        fake.readerHeartbeat = 2L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())

        fake.readerHeartbeat = 0L
        assertFalse(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
    }

    @Test fun newRuntimeSessionRequiresHeartbeatToAdvancePastPreviousReader() {
        val fake = FakeTransport().apply { readerHeartbeat = 41L }
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        fake.readerHeartbeat = 42L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)

        bridge.beginRuntimeSession()
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
        assertFalse(bridge.refreshRuntimeConnectionFromReader())
        fake.readerHeartbeat = 43L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)
    }

    @Test fun reinitializationClearsPreviousConnectionAndRequiresANewHeartbeat() {
        val fake = FakeTransport().apply { readerHeartbeat = 5L }
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        fake.readerHeartbeat = 6L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)

        // A new mapping/session must not inherit the old session's connected state or counter.
        assertTrue(bridge.initialize("/tmp/input.shm"))
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
        assertFalse(bridge.capabilities.runtimeConnectionConfirmed)
        assertFalse(bridge.refreshRuntimeConnectionFromReader())

        fake.readerHeartbeat = 7L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)
    }

    @Test fun unavailableReaderHeartbeatCannotPromoteBridgeToConnected() {
        val fake = FakeTransport().apply { readerHeartbeat = null }
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        assertFalse(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
    }

    @Test fun endingRuntimeSessionReturnsBridgeToWaitingWithoutDestroyingTransport() {
        val fake = FakeTransport().apply { readerHeartbeat = 10L }
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        bridge.beginRuntimeSession()
        fake.readerHeartbeat = 11L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)

        // The supervisor calls this when the target process exits or the monitor is stopped.
        bridge.endRuntimeSession()
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
        assertTrue(bridge.isInitialized())
        assertTrue(bridge.isNativeAvailable())
    }

    @Test fun heartbeatReadFailureDropsStaleConnectionAndRequiresFreshEvidence() {
        val fake = FakeTransport().apply { readerHeartbeat = 5L }
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        fake.readerHeartbeat = 6L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)

        fake.readerHeartbeat = null
        assertFalse(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
        assertFalse(bridge.capabilities.runtimeConnectionConfirmed)

        // The first recovered read only establishes a new baseline.
        fake.readerHeartbeat = 6L
        assertFalse(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
        fake.readerHeartbeat = 7L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)
    }

    @Test fun missingSessionBaselineCannotPromoteAnAlreadyRunningReaderImmediately() {
        val fake = FakeTransport().apply { readerHeartbeat = null }
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))

        fake.readerHeartbeat = 41L
        assertFalse(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
        fake.readerHeartbeat = 42L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)
    }

    @Test fun unavailableNativeTransportClearsConnectedStatus() {
        val fake = FakeTransport().apply { readerHeartbeat = 8L }
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        fake.readerHeartbeat = 9L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())

        fake.nativeAvailable = false
        assertFalse(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_UNSUPPORTED, bridge.status)
        assertFalse(bridge.capabilities.runtimeConnectionConfirmed)
    }

    @Test fun unchangedNonZeroHeartbeatExpiresAndDropsConnectedStatus() {
        val clock = FakeClock()
        val fake = FakeTransport()
        val bridge = RuntimeInputBridge(fake) { clock.nowMs }
        assertTrue(bridge.initialize("/tmp/input.shm"))

        fake.readerHeartbeat = 1L
        clock.advanceBy(200L)
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)

        clock.advanceBy(RuntimeInputBridge.READER_HEARTBEAT_STALE_TIMEOUT_MS + 1L)
        assertFalse(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_READY_WAITING_RUNTIME, bridge.status)
        assertFalse(bridge.capabilities.runtimeConnectionConfirmed)

        // A later counter advance is fresh evidence and reconnects the reader.
        fake.readerHeartbeat = 2L
        clock.advanceBy(200L)
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)
    }

    @Test fun advancingHeartbeatRefreshesTheFreshnessWindow() {
        val clock = FakeClock()
        val fake = FakeTransport()
        val bridge = RuntimeInputBridge(fake) { clock.nowMs }
        assertTrue(bridge.initialize("/tmp/input.shm"))

        fake.readerHeartbeat = 1L
        clock.advanceBy(200L)
        assertTrue(bridge.refreshRuntimeConnectionFromReader())

        clock.advanceBy(1_000L)
        fake.readerHeartbeat = 2L
        assertTrue(bridge.refreshRuntimeConnectionFromReader())

        clock.advanceBy(1_000L)
        assertTrue(bridge.refreshRuntimeConnectionFromReader())
        assertEquals(InputBridgeStatus.BRIDGE_CONNECTED, bridge.status)
    }

    @Test fun neutralizationIsIdempotentAfterBridgeDestroy() {
        val fake = FakeTransport()
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        assertTrue(bridge.neutralizeAllPlayers())
        bridge.destroy()
        assertTrue(bridge.neutralizeAllPlayers())
    }

    @Test fun neutralizationReportsPlayerDisconnectFailures() {
        val fake = FakeTransport()
        val bridge = RuntimeInputBridge(fake)
        assertTrue(bridge.initialize("/tmp/input.shm"))
        fake.disconnectFailures += 2
        assertFalse(bridge.neutralizeAllPlayers())
    }

    @Test fun disconnectWritesNeutralPacketAndMarksPlayerDisconnected() {
        val fake = FakeTransport()
        val bridge = RuntimeInputBridge(fake)
        bridge.initialize("/tmp/input.shm")
        assertTrue(bridge.disconnectPlayer(0))
        assertFalse(fake.lastConnected)
        assertArrayEquals(ByteArray(12), fake.lastPacket)
    }
}
