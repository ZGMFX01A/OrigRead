package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.db.AndroidDatabase
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.*

class SyncAuthLedgerSecurityTest {
    private data class Body(val target: String? = null, val payload: String = "{}")

    private class Fixture {
        val database: AndroidDatabase = mock()
        val dao: SyncAuthLedgerDao = mock()
        val runtime: SyncRuntimeDao = mock()
        val inbox: SyncInboxDao = mock()
        val operations: SyncOperationDao = mock()
        val trustedDevices: SyncTrustedDeviceDao = mock()
        val remote: SyncRemoteApplyCoordinator = mock()
        val keys = SyncDeviceSigningKeyStore()
        val rows = mutableListOf<SyncAuthLedgerEntity>()
        private val store = SyncAuthLedgerStore(database, remote, SyncValidatedAuthObjects())
        val service = AndroidSyncAuthLedgerService(database, keys, store)
        init {
            // 模拟配对已持有 Room 事务；独立写入和回滚由设备测试覆盖，不在生产代码留跳过事务开关。
            whenever(database.inTransaction()).thenReturn(true)
            whenever(database.syncAuthLedgerDao()).thenReturn(dao)
            whenever(database.syncRuntimeDao()).thenReturn(runtime)
            whenever(database.syncInboxDao()).thenReturn(inbox)
            whenever(database.syncOperationDao()).thenReturn(operations)
            whenever(database.syncTrustedDeviceDao()).thenReturn(trustedDevices)
            whenever(remote.trustedPeer("space", "owner")).thenReturn(SyncPeerKey(keys.publicKeySpkiBase64("owner")))
            runBlocking {
                whenever(inbox.listCoverage("space")).thenReturn(emptyList())
                whenever(dao.list("space")).thenAnswer { rows.toList() }
                whenever(dao.upsertAll(any())).thenAnswer { call -> rows.addAll(call.getArgument<List<SyncAuthLedgerEntity>>(0)); Unit }
                whenever(remote.rollbackAuthorization(any(), any())).thenReturn(emptyList())
                whenever(remote.promoteStableAuthorization(eq("space"), any())).thenReturn(0)
            }
        }
        /** 使用生产签名与规范化，按指定任期内序号创建测试事件。 */
        fun signed(type: SyncAuthObjectType, sequence: Long, body: Body = Body()) =
            SyncAuthWireCodec.sign(SyncAuthProtocolObject(
                authObjectId = "", syncSpaceId = "space", authEpoch = 0L, authSequence = sequence,
                objectType = type, authorDeviceId = "owner", ownerDeviceId = "owner", targetDeviceId = body.target,
                payloadJson = body.payload, payloadHash = "", signingDigest = "", authorSignature = "",
                revokeCutoffByActorLane = if (type == SyncAuthObjectType.MEMBER_REVOKE) emptyMap() else null,
            ), keys)
        /** 用与后续授权相同的设备密钥建立根。 */
        suspend fun root(): SyncAuthProtocolObject {
            val ownerKey = keys.publicKeySpkiBase64("owner")
            val root = signed(
                SyncAuthObjectType.SPACE_ROOT,
                0,
                Body(payload = """{"ownerPublicKeySpkiBase64":"$ownerKey","spaceRootPublicKey":"$ownerKey"}"""),
            )
            service.appendAuthObjects("space", listOf(root))
            return root
        }
    }

    /** 无目标成员事件不能先入账再导致名册投影失败；同一序号随后仍可接收有效授权。 */
    @Test fun targetlessMembershipNeverAdvancesLedger(): Unit = runBlocking {
        val f = Fixture()
        val root = f.root()
        val missing = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { f.service.appendAuthObjects("space", listOf(missing)) }
        }
        assertEquals(listOf(root), f.service.getAuthLedger("space").objects)
        val valid = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body("member"))
        f.service.appendAuthObjects("space", listOf(valid))
        assertEquals(listOf(root, valid), f.service.getAuthLedger("space").objects)
        val legacy = SyncGrantHistory(listOf(root, missing), SyncValidatedAuthObjects())
        assertEquals(setOf("owner"), legacy.project(emptyMap()).keys)
    }

    /** 带真签名的错误公钥也不能占用授权序号；补交同序号的有效密钥后可正常投影。 */
    @Test fun malformedMemberKeyNeverPoisonsTrust(): Unit = runBlocking {
        val f = Fixture()
        val root = f.root()
        val payloads = listOf("[]", "null", """{"publicKeySpkiBase64":""}""", """{"publicKeySpkiBase64":{}}""",
            """{"publicKeySpkiBase64":null}""", """{"publicKeySpkiBase64":123}""")
        for (payload in payloads) {
            val invalid = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body(target = "member", payload = payload))
            assertTrue(SyncAuthWireCodec.verify(invalid, f.keys.publicKeySpkiBase64("owner"), f.keys))
            assertThrows(IllegalStateException::class.java) {
                runBlocking { f.service.appendAuthObjects("space", listOf(invalid)) }
            }
            assertEquals(listOf(root), f.service.getAuthLedger("space").objects)
        }
        val key = f.keys.publicKeySpkiBase64("member")
        val valid = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body(target = "member", payload = """{"publicKeySpkiBase64":"$key"}"""))
        f.service.appendAuthObjects("space", listOf(valid))
        val history = SyncGrantHistory(f.service.getAuthLedger("space").objects, SyncValidatedAuthObjects())
        assertEquals(key, history.project(emptyMap())["member"]?.publicKeySpkiBase64)
    }

    @Test fun secondSelfSignedRootCannotReplaceTrust(): Unit = runBlocking {
        val f = Fixture()
        f.root()
        val forged = f.signed(SyncAuthObjectType.SPACE_ROOT, 1, Body(payload = """{"ownerPublicKeySpkiBase64":"${f.keys.publicKeySpkiBase64("attacker")}"}"""))
        assertThrows(IllegalStateException::class.java) { runBlocking { f.service.appendAuthObjects("space", listOf(forged)) } }
        assertEquals(1, f.rows.size)
    }

    @Test fun sequenceIsSignedAndGapsAndCollisionsAreRejected(): Unit = runBlocking {
        val f = Fixture()
        f.root()
        val grant = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body("member"))
        assertFalse(SyncAuthWireCodec.verify(grant.copy(authSequence = 2), f.keys.publicKeySpkiBase64("owner"), f.keys))
        val gap = f.signed(SyncAuthObjectType.MEMBER_GRANT, 2, Body("member"))
        assertThrows(IllegalStateException::class.java) { runBlocking { f.service.appendAuthObjects("space", listOf(gap)) } }
        f.service.appendAuthObjects("space", listOf(grant))
        val conflict = f.signed(SyncAuthObjectType.MEMBER_REVOKE, 1, Body("member"))
        assertThrows(IllegalStateException::class.java) { runBlocking { f.service.appendAuthObjects("space", listOf(conflict)) } }
        assertEquals(2, f.rows.size)
    }

    @Test fun revokeOrderingUsesSequenceAndSurvivesUnorderedStorage(): Unit = runBlocking {
        val f = Fixture()
        val root = f.root()
        val grant = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body("member"))
        val revoke = f.signed(SyncAuthObjectType.MEMBER_REVOKE, 2, Body("member"))
        f.service.appendAuthObjects("space", listOf(revoke, grant))
        assertNull(AndroidSyncAuthLedgerService.computeActiveGrant(listOf(revoke, root, grant), "member"))
        assertEquals(listOf(0L, 1L, 2L), f.service.getAuthLedger("space").objects.map { it.authSequence })
    }

    @Test fun initialRootRequiresConfirmedIdentity(): Unit = runBlocking {
        val f = Fixture()
        whenever(f.remote.trustedPeer("space", "owner")).thenReturn(null)
        assertThrows(IllegalStateException::class.java) { runBlocking { f.root() } }
        assertTrue(f.rows.isEmpty())
    }

    @Test fun stabilityCheckpointPromotesEffectsAndRevokeCannotCrossStableHistory(): Unit = runBlocking {
        val f = Fixture()
        f.root()
        val grant = f.signed(
            SyncAuthObjectType.MEMBER_GRANT,
            1,
            Body("member", """{"publicKeySpkiBase64":"${f.keys.publicKeySpkiBase64("member")}"}"""),
        )
        f.service.appendAuthObjects("space", listOf(grant))
        val checkpoint = f.signed(
            SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
            2,
            Body(payload = """{"acceptedPrefixByActorLane":{"ARTICLE_STATE":{"member-actor":1}}}"""),
        )
        f.service.appendAuthObjects("space", listOf(checkpoint))
        verify(f.remote).promoteStableAuthorization("space", checkpoint)

        whenever(f.operations.hasActorAuthor("space", "member-actor", "member")).thenReturn(true)
        whenever(f.inbox.listCoverage("space")).thenReturn(
            listOf(
                SyncCoverageEntity(
                    syncSpaceId = "space",
                    replicationLaneId = "ARTICLE_STATE",
                    actorIncarnationId = "member-actor",
                    receivedPrefix = 1,
                    appliedPrefix = 1,
                    updatedAt = 1,
                )
            )
        )
        val revoke = f.signed(
            SyncAuthObjectType.MEMBER_REVOKE,
            3,
            // 规范编码省略零前缀，空切点等价于序号 1 之前。
            Body("member"),
        )
        assertThrows(IllegalStateException::class.java) {
            runBlocking { f.service.appendAuthObjects("space", listOf(revoke)) }
        }
        verify(f.remote, never()).rollbackAuthorization(eq(revoke), any())
    }

    /** 根证明没有签入目标公钥，不能凭未确认设备的自报公钥接受恢复。 */
    @Test fun recoveryProofCannotIntroduceUnknownOwnerKey(): Unit = runBlocking {
        val f = Fixture()
        val root = f.root()
        val target = "unknown"
        val material = SyncAuthWireCodec.ownerRecoverySigningMaterial(
            SyncAuthWireCodec.OwnerTransition("space", 1L, target), emptyMap(),
        )
        val key = f.keys.publicKeySpkiBase64(target)
        val proof = f.keys.signBase64("owner", material.toByteArray())
        val request = root.copy(
            authEpoch = 1L, objectType = SyncAuthObjectType.OWNER_RECOVERY, targetDeviceId = target,
            ownerDeviceId = target, payloadJson = """{"publicKeySpkiBase64":"$key","recoveryProof":"$proof"}""",
        )
        val signed = SyncAuthWireCodec.sign(request, f.keys)
        val failure = runCatching { f.service.appendAuthObjects("space", listOf(signed)) }.exceptionOrNull()
        assertEquals("AUTH_FAILED: owner transition target key is not confirmed", failure?.message)
        assertEquals(listOf(root), f.service.getAuthLedger("space").objects)
        val grant = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body(target, """{"publicKeySpkiBase64":"$key"}"""))
        val result = f.service.appendAuthObjects("space", listOf(signed, grant))
        assertEquals(target, result.ownerDeviceId)
    }

    /** 整批共享前驱索引，乱序、重复输入不再为每一项重扫完整历史。 */
    @Test fun batchReadsOnlyPredecessorsAndReceipt(): Unit = runBlocking {
        val f = Fixture()
        val root = f.root()
        val grants = (1L..32L).map { f.signed(SyncAuthObjectType.MEMBER_GRANT, it, Body("member-$it")) }
        clearInvocations(f.dao)
        val page = f.service.appendAuthObjects("space", grants.reversed() + grants)
        assertEquals(listOf(root) + grants, page.objects)
        verify(f.dao, times(2)).list("space")
        verify(f.dao, times(grants.size)).upsertAll(any())
    }

    /** 使用真实签名账本，网络边界只控制响应历史及应答时机。 */
    private class Exchange(val f: Fixture, val endpoint: SyncEndpointSession = mock()) {
        private val peer = SyncSessionPeer(
            session = endpoint, negotiation = SyncSessionNegotiation("space", "owner", "member", SyncPeerCapabilities()),
            binding = SyncLocalSpaceBindingEntity(1, "space", "ACTIVE", createdAt = 1, updatedAt = 1),
            options = SyncSessionOptions(), localPolicy = emptyMap(),
        )

        /** LAN 的真实授权由持久化的 member grant 决定，不能把空云端当已配对的设备。 */
        suspend fun run(lan: Boolean = false) {
            val selected = if (!lan) peer else SyncSessionPeer(
                session = endpoint,
                negotiation = peer.negotiation.copy(capabilities = SyncPeerCapabilities(
                    syncCompatibilityVersion = SYNC_COMPATIBILITY_VERSION, pagedSnapshots = true,
                )),
                binding = peer.binding, options = peer.options, localPolicy = peer.localPolicy,
            )
            SyncSessionAuthority(selected, f.service, mock()).exchange()
        }

        /** 将真实 TLS 挑战得到的公钥和持久配对绑定在同一测试会话上。 */
        suspend fun pair() {
            val key = f.keys.publicKeySpkiBase64("member")
            val trusted = SyncTrustedDeviceEntity(
                id = "space:member", syncSpaceId = "space", deviceId = "member", staticPublicKey = key,
                fingerprint = "fp", displayName = "member", platform = "DESKTOP", trustState = "TRUSTED",
                pairedAt = 1L, lastSeenAt = 1L,
            )
            whenever(f.trustedDevices.find("space", "member")).thenReturn(trusted)
            whenever(f.trustedDevices.findBoundPeer("space", "member")).thenReturn(trusted)
            val endpoints = mock<SyncEndpointDao>()
            whenever(f.database.syncEndpointDao()).thenReturn(endpoints)
            whenever(endpoints.listAll()).thenReturn(emptyList())
            whenever(endpoint.authenticatedLanPeer).thenReturn(SyncConfirmedIdentity("member", key))
        }

        /** 仅成功响应的完整历史能证明本次提交；不接受同长度的不同签名。 */
        suspend fun respond(objects: List<SyncAuthProtocolObject>) {
            whenever(endpoint.getAuthLedger()).thenReturn(SyncAuthLedgerPage(objects))
        }

        /** 断言精确失败类别，不让会话中的其他异常混入协议预期。 */
        suspend fun expectError(code: String, lan: Boolean = false) {
            val error = runCatching { run(lan) }.exceptionOrNull()
            assertTrue(error.toString(), error?.message.orEmpty().startsWith(code))
        }
    }

    /** 首次交换没有共同历史，重连只推缺失段，随后完全相同的历史不再 POST。 */
    @Test fun exchangeSendsOnlyOneAtomicSuffix(): Unit = runBlocking {
        val f = Fixture()
        val root = f.root()
        val grant = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body("member"))
        val revoke = f.signed(SyncAuthObjectType.MEMBER_REVOKE, 2, Body("member"))
        val history = listOf(root, grant, revoke)
        f.service.appendAuthObjects("space", history.drop(1))
        val exchange = Exchange(f)
        whenever(exchange.endpoint.pushAuthObjects(any())).thenReturn(SyncAuthLedgerPage(history))
        for (prefix in listOf(emptyList(), listOf(root), history)) {
            exchange.respond(prefix)
            exchange.run()
        }
        verify(exchange.endpoint).pushAuthObjects(history)
        verify(exchange.endpoint).pushAuthObjects(listOf(grant, revoke))
        verify(exchange.endpoint, times(2)).pushAuthObjects(any())
    }

    /** 分叉、倒序和回执缺项不能作为成功或误发整条历史。 */
    @Test fun invalidHistoryIsNeverAcknowledged(): Unit = runBlocking {
        val f = Fixture()
        val root = f.root()
        val exchange = Exchange(f)
        val grant = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body("member"))
        val revoke = f.signed(SyncAuthObjectType.MEMBER_REVOKE, 2, Body("member"))
        exchange.respond(listOf(root, revoke, grant))
        exchange.expectError("AUTH_SEQUENCE_GAP")
        exchange.respond(listOf(root, grant, grant))
        exchange.expectError("AUTH_SEQUENCE_GAP")
        assertEquals(listOf(root), f.service.getAuthLedger("space").objects)
        f.service.appendAuthObjects("space", listOf(grant))
        exchange.respond(listOf(root, f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body("different"))))
        exchange.expectError("AUTH_COLLISION")
        exchange.respond(listOf(SyncAuthWireCodec.sign(root.copy(syncSpaceId = "other"), f.keys)))
        exchange.expectError("AUTH_SPACE_MISMATCH")
        verify(exchange.endpoint, never()).pushAuthObjects(any())
        exchange.respond(listOf(root))
        whenever(exchange.endpoint.pushAuthObjects(listOf(grant))).thenReturn(SyncAuthLedgerPage(listOf(root)))
        exchange.expectError("AUTH_FAILED: incomplete")
    }

    /** 已换钥的设备不能在原 TLS 会话上继续，下一轮也不得向旧连接发起 AUTH 请求。 */
    @Test fun exchangeRejectsReplacedKeyOnSameDeviceId(): Unit = runBlocking {
        val f = Fixture()
        val root = f.root()
        val grant = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body("member"))
        f.service.appendAuthObjects("space", listOf(grant))
        val exchange = Exchange(f)
        exchange.pair()
        val replacement = f.keys.publicKeySpkiBase64("replacement")
        val changed = f.signed(SyncAuthObjectType.MEMBER_GRANT, 2,
            Body("member", """{"publicKeySpkiBase64":"$replacement"}"""))
        exchange.respond(listOf(root, grant, changed))
        exchange.expectError("AUTH_REVOKED", lan = true)
        assertEquals(changed, f.service.getAuthLedger("space").objects.last())
        exchange.expectError("AUTH_REVOKED", lan = true)
        verify(exchange.endpoint, times(1)).getAuthLedger()
        verify(exchange.endpoint, never()).pushAuthObjects(any())
    }

    /** GET 和 POST 都可能带来新撤销。它须先持久提交，随后中止当前 LAN 会话。 */
    @Test fun exchangeStopsOnConcurrentRevocation(): Unit = runBlocking {
        for (inReceipt in listOf(false, true)) {
            val f = Fixture()
            val root = f.root()
            val grant = f.signed(SyncAuthObjectType.MEMBER_GRANT, 1, Body("member"))
            val revoke = f.signed(SyncAuthObjectType.MEMBER_REVOKE, 2, Body("member"))
            f.service.appendAuthObjects("space", listOf(grant))
            val exchange = Exchange(f)
            exchange.pair()
            val history = listOf(root, grant, revoke)
            exchange.respond(if (inReceipt) listOf(root) else history)
            whenever(exchange.endpoint.pushAuthObjects(any())).thenReturn(SyncAuthLedgerPage(history))
            exchange.expectError("AUTH_REVOKED", lan = true)
            assertEquals(history, f.service.getAuthLedger("space").objects)
            verify(exchange.endpoint, times(if (inReceipt) 1 else 0)).pushAuthObjects(any())
        }
    }
}
