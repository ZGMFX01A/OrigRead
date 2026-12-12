package me.ash.reader.infrastructure.sync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 使用真实 P-256 密钥验证双向确认的状态和签名约束。 */
class SyncPairingConfirmationTest {
    private val local = SyncPairing.generateEphemeralKeyPair()
    private val remote = SyncPairing.generateEphemeralKeyPair()
    private val now = System.currentTimeMillis()
    private val session = ActivePairingSession(
        sessionId = "session", localAccountId = 1, syncSpaceId = "space", role = "RESPONDER",
        remoteDeviceId = "remote", remoteDisplayName = "Desktop", remotePlatform = "DESKTOP",
        remoteStaticPublicKey = SyncPairing.encodePublicKeySpki(remote.public),
        remoteFingerprint = "peer", localFingerprint = "local", sasCode = "1111-2222-3333",
        status = "WAITING_CONFIRMATION", localConfirmed = false, remoteConfirmed = false, expiresAt = now + 1_000L,
    )

    /** 由握手对端签出请求，测试中只篡改指定字段。 */
    private fun signed(sas: String = session.sasCode, confirmed: Boolean = true): PairingConfirmRequest {
        val fields = PairingConfirmRequest(
            sessionId = session.sessionId, syncSpaceId = session.syncSpaceId, deviceId = session.remoteDeviceId,
            sasCode = sas, confirmed = confirmed, timestamp = now, signature = "",
        )
        return fields.copy(signature = SyncPairing.signData(remote.private, SyncPairing.pairingConfirmPayload(fields)))
    }

    @Test
    fun unverifiedRefusalCannotChangeTheWaitingSession() {
        val request = signed()
        val forged = listOf(
            request.copy(sasCode = "different"), request.copy(confirmed = false), request.copy(deviceId = "other"),
            request.copy(syncSpaceId = "other"), request.copy(sessionId = "other"), request.copy(signature = "!!"),
            request.copy(timestamp = Long.MIN_VALUE),
        )
        for (invalid in forged) {
            val decision = inspectConfirmation(session, invalid)
            assertNotNull(decision.error)
            assertSame(session, decision.next)
        }
        val accepted = inspectConfirmation(session, request)
        assertTrue(accepted.next.remoteConfirmed)
        assertNull(accepted.error)
    }

    @Test
    fun signedRefusalOrSasMismatchIsTerminal() {
        for (refusal in listOf(signed("different"), signed(confirmed = false))) {
            val rejected = inspectConfirmation(session, refusal).next
            assertEquals("REJECTED", rejected.status)
            assertSame(rejected, inspectConfirmation(rejected, signed()).next)
        }
    }

    @Test
    fun validReplayAfterLostReceiptNeedsNoNewAuthorizationAndIsVerifiable() {
        val committed = session.copy(
            status = "CONFIRMED", localConfirmed = true, remoteConfirmed = true, expiresAt = now - 1L,
        )
        val sender = session.copy(remoteStaticPublicKey = SyncPairing.encodePublicKeySpki(local.public))
        for (time in listOf(now, now + 1L)) {
            val replay = inspectConfirmation(committed, signed())
            assertSame(committed, replay.next)
            assertNull(replay.error)
            val receipt = pairingReceipt(replay.next, time) { SyncPairing.signData(local.private, it) }
            assertEquals("CONFIRMED", receipt.status)
            assertEquals(time, receipt.timestamp)
            verifyPairingReceipt(sender, receipt)
        }
        val forged = inspectConfirmation(committed, signed().copy(sasCode = "different"))
        assertNotNull(forged.error)
        assertSame(committed, forged.next)
    }

    @Test
    fun waitingReceiptAndItsTimestampAreSigned() {
        val receipt = pairingReceipt(session, now) { SyncPairing.signData(remote.private, it) }
        assertEquals("WAITING_PEER", receipt.status)
        verifyPairingReceipt(session, receipt)
        assertTrue(runCatching { verifyPairingReceipt(session, receipt.copy(timestamp = now + 1L)) }.isFailure)
        assertTrue(runCatching { verifyPairingReceipt(session, receipt.copy(status = "CONFIRMED")) }.isFailure)
    }

    @Test
    fun ownerGrantIsNotAReceiptOfRemoteImport() {
        val granted = session.copy(localConfirmed = true, remoteConfirmed = true).afterLocalCommit(awaitPeer = true)
        assertEquals("WAITING_PEER", granted.status)
        assertEquals("CONFIRMED", pairingReceipt(granted, now) { SyncPairing.signData(local.private, it) }.status)
        assertSame(granted, inspectConfirmation(granted, signed()).next)
        for (status in listOf("WAITING_PEER", "REJECTED", "EXPIRED")) {
            val result = granted.applyPairingReceipt(PairingConfirmResponse(session.sessionId, status, "对端诊断"))
            assertEquals(status, result.status)
            assertTrue(result.failureMessage!!.contains("对端诊断"))
        }
        val completed = granted.applyPairingReceipt(PairingConfirmResponse(session.sessionId, "CONFIRMED"))
        assertEquals("CONFIRMED", completed.status)
    }

    @Test
    fun cancelledAndHistoricalSessionsCannotOverrideTheNewRequest() {
        val previous = session.copy(status = "CONFIRMED", failureMessage = "old")
        val cancelled = session.copy(status = "CANCELLED", failureMessage = "late")
        val active = session.copy(sessionId = "new")
        val state = SyncManagerState(lastError = "old", activePairingSession = previous)
        val next = state.withPairingSessions(listOf(active, cancelled, previous))
        assertEquals(active, next.activePairingSession)
        assertNull(next.lastError)
        assertEquals(SyncStatusPhase.WAITING_CONFIRMATION, next.phase)
        val closed = next.withPairingSessions(listOf(cancelled, previous))
        assertNull(closed.activePairingSession)
        assertEquals("late", closed.lastError)
    }

    @Test
    fun staleListenerOrAccountCannotAdoptManualProbe() {
        val listener = PairingListener(8788)
        val binding = SyncLocalSpaceBindingEntity(
            localAccountId = 1, syncSpaceId = "space", lifecycleState = "ACTIVE", createdAt = now, updatedAt = now,
        )
        val intent = PairingIntent(PairingOrigin(binding, "device", 1L), listener)
        assertTrue(intent.matches(listener, 1, 1L))
        assertTrue(!intent.matches(null, 1, 1L))
        assertTrue(!intent.matches(PairingListener(8788), 1, 1L))
        assertTrue(!intent.matches(listener, 1, 3L))
        assertTrue(!intent.matches(listener, 2, 1L))
        assertTrue(runCatching { PairingListener(0) }.isFailure)
    }

    @Test
    fun nonZeroEpochIsStoredWithTrust() {
        assertEquals(3L, PairingCommit(now, 3L).trustedDevice(session).authEpoch)
    }

    @Test
    fun sameDevicePreservesItsOriginalAndScopedEndpointIds() {
        val first = SyncEndpointEntity(
            endpointId = "lan:peer:1", syncSpaceId = "reader", baseUrl = "https://127.0.0.1:8788",
            transport = "LAN", createdAt = now, updatedAt = now,
        )
        val key = SyncLanEndpointKey("reader:二", "peer:1")
        val second = first.copy(syncSpaceId = "reader:二", endpointId = key.resolve(listOf(first)))
        assertEquals("lan-space:8:reader:二:peer:1", second.endpointId)
        assertEquals("peer:1", second.pairedDeviceId())
        assertEquals("peer:1", first.pairedDeviceId())
        assertEquals(second.endpointId, key.resolve(listOf(second)))
        assertTrue(!key.matches(first))
        assertTrue(!key.matches(first.copy(syncSpaceId = "reader:二", endpointId = "lan:peer:10")))
        assertTrue(!key.matches(second.copy(transport = "CLOUD")))
        assertTrue(runCatching { lanDeviceId("reader", second.endpointId) }.isFailure)
    }
}
