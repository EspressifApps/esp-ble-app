package com.espressif.espbleapp.protocol

import com.espressif.espbleapp.data.TagRecord
import com.espressif.espbleapp.data.TaskStatus
import com.espressif.espbleapp.transport.ApConnectionState
import com.espressif.espbleapp.transport.ApTransport
import com.espressif.espbleapp.transport.BleDeviceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReprovisionTest {
    private class FakeAp : ApTransport {
        override val connectionState = MutableStateFlow(ApConnectionState.Ready)
        override val incomingLines = MutableSharedFlow<String>(extraBufferCapacity = 16)
        override val scannedDevices = MutableStateFlow(emptyList<BleDeviceInfo>())
        override suspend fun startScan() = Unit
        override suspend fun stopScan() = Unit
        override suspend fun connect(address: String) = Unit
        override suspend fun disconnect() = Unit
        override suspend fun sendBytes(bytes: ByteArray, onProgress: ((Int) -> Unit)?) = Unit
        var identity = """"ble_addr":"aa:bb:cc:dd:ee:01","addr_type":1,"esl_id":7,"group_id":2"""
        var state = """"product_state":"quarantined","quarantine_reason":"tag_unassociated","provision_phase":"active""""
        val commands = mutableListOf<JsonObject>()
        var lastTarget: JsonObject? = null
        var supported = true
        var dropReply = false
        var dropList = false
        var droppedListId: String? = null
        var beforeReply: String? = null
        var immediateEvent: String? = null
        var reject = false
        override suspend fun sendLine(json: String) {
            val req = EspJson.parseToJsonElement(json).jsonObject
            val args = req.obj("data")!!
            commands.add(args)
            if (args.string("cmd") == "list_tags" && dropList) {
                droppedListId = req.string("id")
                return
            }
            beforeReply?.let { beforeReply = null; incomingLines.emit(it) }
            val response = when (args.string("cmd", req.string("op"))) {
                "hello" -> if (supported) """{"capabilities":["provision_tag","reprovision_tag","cancel_provision"]}""" else "{}"
                "get_ap_status" -> "{}"
                "cancel_provision" -> """{"status":"ok"}"""
                "list_tags" -> """{"tags":[{$identity,$state}]}"""
                "ping", "display_image", "led_control", "refresh_display", "transfer_image_to_tag",
                "unassociate", "transfer_badge_image_to_tag" -> """{"status":"accepted"}"""
                "provision_tag", "reprovision_tag" -> {
                    lastTarget = args.obj("tag")
                    if (dropReply) return
                    """{"status":"accepted","esl_id":7,"group_id":2}"""
                }
                else -> error("Unexpected request $json")
            }
            if (reject) {
                incomingLines.emit("""{"id":"${req.string("id")}","ok":false,"error":"busy"}""")
                return
            }
            incomingLines.emit("""{"id":"${req.string("id")}","ok":true,"data":$response}""")
            immediateEvent?.let {
                immediateEvent = null
                incomingLines.emit(it)
            }
        }
    }

    @Test
    fun switchingApInvalidatesSelectionAndRejectsSameIdsWithDifferentAddress() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val old = client.tags.value.single()
            val firstSession = client.inventorySession.value
            assertNotNull(firstSession)
            ap.connectionState.value = ApConnectionState.Disconnected
            runCurrent()
            ap.dropList = true
            ap.connectionState.value = ApConnectionState.Ready
            runCurrent()
            assertNull(client.inventorySession.value)
            assertTrue(client.tags.value.isEmpty())
            assertTrue(runCatching { client.unassociateTag(old) }.isFailure)
            ap.dropList = false
            ap.identity = ap.identity.replace("ee:01", "ee:22")
            val replacement = client.listTags().single()
            assertNotEquals(firstSession, client.inventorySession.value)
            assertEquals(old.eslId, replacement.eslId)
            assertEquals(old.groupId, replacement.groupId)
            assertTrue(runCatching { client.unassociateTag(old) }.isFailure)
            assertTrue(runCatching { client.reprovisionTag(old) }.isFailure)
            assertTrue(ap.commands.none { it.string("cmd") in listOf("unassociate", "reprovision_tag") })
            assertEquals(TaskStatus.Accepted, client.unassociateTag(replacement).status)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun completionBeforeAckMustMatchAssignedIds() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val addr = "aa:bb:cc:dd:ee:02"
            ap.beforeReply = """{"event":"provision_complete","cmd":"provision_tag","ble_addr":"$addr","esl_id":8,"group_id":2}"""
            val result = client.provisionTag(addr, groupId = 2)
            runCurrent()
            assertEquals(7, result.tagEslId)
            assertEquals(TaskStatus.Accepted, client.tasks.value.first().status)
            ap.incomingLines.emit("""{"event":"provision_complete","cmd":"provision_tag","ble_addr":"$addr","esl_id":7,"group_id":2}""")
            assertEquals(TaskStatus.Ok, client.awaitResult(result).status)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun completionClearsRunningStageEvenWhenBothRefreshesTimeOut() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val task = client.reprovisionTag(client.tags.value.single())
            ap.state = """"reprovision_state":"running","provision_phase":"configured","provision_stage":"synchronizing""""
            client.listTags()
            ap.dropList = true
            ap.incomingLines.emit("""{"event":"provision_complete","cmd":"reprovision_tag",${ap.identity}}""")
            assertEquals(TaskStatus.Ok, client.awaitResult(task).status)
            runCurrent()
            assertFalse(client.tags.value.single().provisioning)
            testScheduler.advanceTimeBy(11_000)
            runCurrent()
            val completed = client.tags.value.single()
            assertFalse(completed.provisioning)
            assertEquals("active", completed.provisionPhase)
            assertFalse(completed.canRetryProvision)
            assertFalse(completed.canReprovision)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun earlyEventsAreReplayedInOrderOnlyForAcceptedRequests() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val addr = client.tags.value.single().bleAddr
            val complete = """{"event":"provision_complete","cmd":"provision_tag",${ap.identity}}"""
            ap.beforeReply = complete
            ap.reject = true
            assertTrue(runCatching { client.provisionTag(addr, groupId = 2) }.isFailure)
            assertEquals(TaskStatus.Error, client.tasks.value.first().status)
            ap.reject = false
            runCurrent()
            ap.beforeReply = """{"event":"provision_progress","cmd":"provision_tag",${ap.identity},"stage":"connecting"}"""
            ap.immediateEvent = complete.replace("group_id\":2", "group_id\":3")
            val next = client.provisionTag(addr)
            runCurrent()
            assertEquals("connecting", client.tasks.value.first().detail)
            ap.incomingLines.emit(complete)
            assertEquals(TaskStatus.Ok, client.awaitResult(next).status)
            runCurrent()
            ap.beforeReply = complete
            assertEquals(TaskStatus.Ok, client.awaitResult(client.provisionTag(addr)).status)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun lateRunningSnapshotCannotRestoreBusyAfterReconnectedFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            ap.state = """"reprovision_state":"running","provision_stage":"synchronizing","provision_phase":"configured""""
            client.start()
            runCurrent()
            val tag = client.tags.value.single()
            assertTrue(tag.provisioning)
            assertTrue(runCatching { client.cancelProvision(tag) }.isFailure)
            val failure = """{"event":"provision_failed","cmd":"reprovision_tag",${ap.identity},"reason":"timeout"}"""
            ap.incomingLines.emit(failure.replace("reprovision_tag", "provision_tag"))
            runCurrent()
            assertTrue(client.tags.value.single().provisioning)
            ap.dropList = true
            val pendingList = async { client.listTags() }
            runCurrent()
            val requestId = checkNotNull(ap.droppedListId)
            ap.incomingLines.emit(failure)
            ap.incomingLines.emit("""{"id":"$requestId","ok":true,"data":{"tags":[{${ap.identity},${ap.state}}]}}""")
            assertTrue(pendingList.await().single().canRetryReprovision)
            runCurrent()
            assertTrue(client.tags.value.single().canRetryReprovision)
            assertEquals("timeout", client.tags.value.single().failureReason)
            assertFalse(client.tags.value.single().canRetryProvision)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun ordinaryProvisionRetriesReservedIdsAndCancelsOnlyIdleReservations() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val addr = client.tags.value.single().bleAddr
            val original = client.provisionTag(addr, 1, groupId = 2)
            val failure = """{"event":"provision_failed","cmd":"provision_tag",${ap.identity},"reason":"timeout"}"""
            ap.state = """"provision_phase":"prepared","reprovision_state":null"""
            ap.incomingLines.emit(failure)
            assertEquals(TaskStatus.Error, client.awaitResult(original).status)
            runCurrent()
            val reserved = client.tags.value.single()
            for (phase in listOf("prepared", "bonded", "configured")) {
                val idle = reserved.copy(provisionPhase = phase)
                assertTrue(idle.canRetryProvision)
                assertFalse(idle.canReprovision)
                assertFalse(idle.copy(provisionStage = "connecting").canRetryProvision)
                assertFalse(idle.copy(reprovisionState = "retry").canRetryProvision)
            }
            assertFalse(reserved.copy(valid = false).canRetryProvision)
            assertFalse(reserved.copy(provisionPhase = "active").canRetryProvision)
            val retry = client.retryProvision(reserved)
            val cmd = ap.commands.last()
            assertEquals("provision_tag", cmd.string("cmd"))
            assertEquals(7, cmd.int("esl_id"))
            assertEquals(2, cmd.int("group_id"))
            assertEquals(addr, cmd.obj("tag")!!.string("ble_addr"))
            assertEquals(1, cmd.obj("tag")!!.int("addr_type"))
            assertTrue(runCatching { client.cancelProvision(reserved) }.isFailure)
            ap.state = """"provision_phase":"bonded","provision_stage":"configuring""""
            assertFalse(client.listTags().single().canRetryProvision)
            ap.dropList = true
            ap.incomingLines.emit(failure)
            assertEquals(TaskStatus.Error, client.awaitResult(retry).status)
            runCurrent()
            val incomplete = client.tags.value.single()
            assertTrue(incomplete.canRetryProvision)
            ap.state = """"provision_phase":"configured","failure_reason":"timeout""""
            ap.dropList = false
            testScheduler.advanceTimeBy(5_100)
            runCurrent()
            assertEquals("configured", client.tags.value.single().provisionPhase)
            assertTrue(client.tags.value.single().canRetryProvision)
            ap.identity = ap.identity.replace("ee:01", "ee:22")
            val updated = client.listTags().single()
            assertTrue(runCatching { client.cancelProvision(incomplete) }.isFailure)
            client.cancelProvision(updated)
            val cancel = ap.commands.single { it.string("cmd") == "cancel_provision" }
            assertEquals(EspJsonlRpc.tagSelector(7, 2), cancel.obj("tag"))
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun initialProvisionWaitsThroughConfigurationAndPast() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val task = client.provisionTag("AA:BB:CC:DD:EE:01", 1, groupId = 2)
            assertEquals(TaskStatus.Accepted, task.status)
            val result = async { client.awaitResult(task) }
            val prefix = """"cmd":"provision_tag",${ap.identity}"""
            for (stage in listOf("retrying", "connecting", "configuring", "synchronizing")) {
                ap.incomingLines.emit("""{"event":"provision_progress",$prefix,"stage":"$stage"}""")
                runCurrent()
                assertEquals(TaskStatus.Running, client.tasks.value.first().status)
                assertEquals(stage, client.tasks.value.first().detail)
                assertFalse(result.isCompleted)
            }
            ap.state = """"product_state":"recovering","provision_phase":"configured""""
            client.listTags()
            ap.state = """"product_state":"online","time_synced":false,"provision_phase":"active""""
            client.listTags()
            runCurrent()
            assertFalse(result.isCompleted)
            ap.incomingLines.emit("""{"event":"provision_complete",${prefix.replace("group_id\":2", "group_id\":1")}}""")
            ap.incomingLines.emit("""{"event":"provision_complete",${prefix.replace("ee:01", "ee:02")}}""")
            runCurrent()
            assertFalse(result.isCompleted)
            ap.state = """"product_state":"online","time_synced":true,"provision_phase":"active""""
            ap.incomingLines.emit("""{"event":"provision_complete",$prefix}""")
            assertEquals(TaskStatus.Ok, result.await().status)
            runCurrent()
            assertTrue(client.tags.value.single().isControllable)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun fastFailureLegacyFailureAndLostCompletion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val addr = "aa:bb:cc:dd:ee:01"
            ap.immediateEvent = """{"event":"provision_failed","ble_addr":"$addr","reason":"connect timeout"}"""
            val failed = client.awaitResult(client.provisionTag(addr, groupId = 2))
            assertEquals(TaskStatus.Error, failed.status)
            assertEquals("connect timeout", failed.detail)
            runCurrent()
            val task = client.provisionTag(addr, groupId = 2)
            ap.state = """"product_state":"online","time_synced":true,"provision_phase":"active""""
            assertEquals(TaskStatus.Ok, client.awaitResult(task, 100).status)
            val missing = client.provisionTag("aa:bb:cc:dd:ee:02", groupId = 2)
            assertEquals(TaskStatus.Timeout, client.awaitResult(missing, 100).status)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun imageWaitsForTargetConnectionBeforeTransferAndForResultBeforeCompletion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val target = """{"esl_id":7,"group_id":2}"""
            val zero = """{"event":"image_transfer_progress","esl_id":7,"offset":0,"total":4736}"""
            val connected = """{"event":"tag_state_changed","tag":$target,"state":"updating"}"""
            val complete = """{"event":"command_result","cmd":"transfer_image_to_tag","tag":$target,"status":"ok"}"""
            val transfer = client.transferImageToTag(7, 2, 1001)
            val result = async { client.awaitResult(transfer) }
            ap.incomingLines.emit(zero)
            ap.incomingLines.emit(connected.replace("group_id\":2", "group_id\":1"))
            ap.incomingLines.emit(connected.replace("esl_id\":7", "esl_id\":8"))
            runCurrent()
            assertEquals(TaskStatus.Accepted, client.tasks.value.first().status)
            ap.incomingLines.emit(connected)
            ap.incomingLines.emit(zero)
            runCurrent()
            assertEquals(TaskStatus.Running, client.tasks.value.first().status)
            assertFalse(result.isCompleted)
            ap.incomingLines.emit(complete)
            assertEquals(TaskStatus.Ok, result.await().status)
            ap.incomingLines.emit(connected)
            runCurrent()
            assertEquals(TaskStatus.Ok, client.tasks.value.first().status)

            // APs without a state change event can still report actual bytes sent.
            val next = client.transferImageToTag(7, 2, 1002)
            ap.incomingLines.emit(zero.replace("offset\":0", "offset\":256"))
            runCurrent()
            assertEquals(TaskStatus.Running, client.tasks.value.first().status)
            ap.incomingLines.emit(complete.replace("ok", "error"))
            assertEquals(TaskStatus.Error, client.awaitResult(next).status)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun commandResultMatchesBothIdsAndEarlyRepliesAreNotOverwritten() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val response = """{"event":"command_result","cmd":"ping","tag":{"esl_id":7,"group_id":2},"status":"ok"}"""
            val ping = client.pingTag(7, 2)
            val result = async { client.awaitResult(ping) }
            ap.incomingLines.emit(response.replace("group_id\":2", "group_id\":1"))
            ap.incomingLines.emit(response.replace("ping", "led_control"))
            runCurrent()
            assertFalse(result.isCompleted)
            ap.incomingLines.emit(response.replace("ok", "timeout"))
            assertEquals(TaskStatus.Timeout, result.await().status)
            ap.immediateEvent = response.replace("ping", "display_image")
            assertEquals("ok", client.displayImageAwait(7, 2))
            ap.immediateEvent = response.replace("ping", "unassociate").replace("ok", "error")
            assertEquals(TaskStatus.Error, client.awaitResult(client.unassociateTag(client.tags.value.single())).status)
            runCurrent()
            ap.reject = true
            assertTrue(runCatching { client.ledControl(7, 2) }.isFailure)
            assertEquals(TaskStatus.Error, client.tasks.value.first().status)
            ap.reject = false
            val transfer = client.transferBadgeImageToTag(7, 2, 1, 0)
            ap.incomingLines.emit("""{"event":"badge_transfer_progress","esl_id":7,"offset":32,"total":64}""")
            runCurrent()
            assertEquals(TaskStatus.Running, client.tasks.value.first().status)
            ap.incomingLines.emit(response.replace("ping", "transfer_badge_image_to_tag"))
            assertEquals(TaskStatus.Ok, client.awaitResult(transfer).status)
            val waiting = client.refreshDisplay(7, 2)
            ap.connectionState.value = ApConnectionState.Disconnected
            assertEquals(TaskStatus.Cancelled, client.awaitResult(waiting).status)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun preservesBothIdsAndWaitsForMatchingCompletion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val tag = client.tags.value.single()
            assertTrue(tag.canReprovision)
            assertEquals(TaskStatus.Accepted, client.reprovisionTag(tag).status)
            assertEquals(EspJson.parseToJsonElement("{${ap.identity}}"), ap.lastTarget)
            assertEquals(EslErrors.BUSY, (runCatching { client.reprovisionTag(tag) }.exceptionOrNull() as EslRpcException).code)
            ap.state = """"reprovision_state":"running","provision_phase":"prepared""""
            ap.incomingLines.emit("""{"event":"provision_complete","cmd":"reprovision_tag",${ap.identity.replace("group_id\":2", "group_id\":1")}}""")
            runCurrent()
            assertEquals(TaskStatus.Accepted, client.tasks.value.first().status)
            ap.state = """"reprovision_state":"retry","provision_phase":"configured""""
            ap.incomingLines.emit("""{"event":"provision_failed","cmd":"reprovision_tag",${ap.identity},"reason":"timeout"}""")
            runCurrent()
            assertEquals(TaskStatus.Error, client.tasks.value.first().status)
            assertTrue(client.tags.value.single().canRetryReprovision)
            client.reprovisionTag(client.tags.value.single())
            ap.state = """"product_state":"online","time_synced":true,"provision_phase":"active""""
            ap.incomingLines.emit("""{"event":"provision_complete","cmd":"reprovision_tag",${ap.identity}}""")
            runCurrent()
            assertEquals(TaskStatus.Ok, client.tasks.value.first().status)
            assertTrue(client.tags.value.single().isControllable)
            assertFalse(client.tags.value.single().canReprovision)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun reconnectUsesApStateAndRefreshRecoversLostCompletion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            client.reprovisionTag(client.tags.value.single())
            ap.connectionState.value = ApConnectionState.Disconnected
            runCurrent()
            assertNull(client.helloInfo.value)
            assertEquals(TaskStatus.Cancelled, client.tasks.value.first().status)
            ap.state = """"reprovision_state":"running","provision_phase":"prepared""""
            ap.connectionState.value = ApConnectionState.Ready
            runCurrent()
            assertEquals("running", client.tags.value.single().reprovisionState)
            assertFalse(client.tags.value.single().canReprovision)
            ap.incomingLines.emit("""{"event":"provision_progress","cmd":"reprovision_tag",${ap.identity},"stage":"synchronizing"}""")
            runCurrent()
            assertEquals("synchronizing", client.tags.value.single().provisionStage)
            assertEquals(TaskStatus.Cancelled, client.tasks.value.first().status)
            ap.state = """"reprovision_state":"retry","provision_phase":"prepared""""
            val retry = client.listTags().single()
            assertTrue(retry.canRetryReprovision)
            assertEquals(TaskStatus.Accepted, client.reprovisionTag(retry).status)
            ap.state = """"product_state":"online","time_synced":true,"provision_phase":"active""""
            assertTrue(client.listTags().single().isControllable)
            assertEquals(TaskStatus.Ok, client.tasks.value.first().status)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun broadcastWaitsForGroupResultAndExposesSkippedApSlot() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp()
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val broadcast = client.displayImage(255, 2)
            val result = async { client.awaitResult(broadcast) }
            val event = """{"event":"command_result","cmd":"display_image","tag":{"esl_id":255,"group_id":2},"status":"ok","ap_displayed":false}"""
            ap.incomingLines.emit(event.replace("255", "7"))
            runCurrent()
            assertFalse(result.isCompleted)
            ap.incomingLines.emit(event)
            val complete = result.await()
            assertEquals(TaskStatus.Ok, complete.status)
            assertEquals(255, complete.tagEslId)
            assertEquals(false, complete.apDisplayed)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun oldApAndLostReplyLeaveNoPendingRequest() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ap = FakeAp().apply { supported = false }
        val client = EslRpcClient(ap, backgroundScope)
        try {
            client.start()
            runCurrent()
            val tag = client.tags.value.single()
            assertEquals(EslErrors.UNSUPPORTED_CMD, (runCatching { client.reprovisionTag(tag) }.exceptionOrNull() as EslRpcException).code)
            assertNull(ap.lastTarget)
            ap.supported = true
            client.hello()
            ap.dropReply = true
            assertEquals(EslErrors.TIMEOUT, (runCatching { client.reprovisionTag(tag) }.exceptionOrNull() as EslRpcException).code)
            assertEquals(TaskStatus.Timeout, client.tasks.value.first().status)
            assertTrue(client.hello().supportsReprovision)
            assertFalse(TagRecord(productState = "offline", provisionPhase = "active").canReprovision)
            assertFalse(tag.copy(quarantineReason = "bond_mismatch").canReprovision)
            assertFalse(tag.copy(quarantineReason = null, provisionPhase = "prepared").canReprovision)
        } finally {
            client.stop()
            Dispatchers.resetMain()
        }
    }
}
