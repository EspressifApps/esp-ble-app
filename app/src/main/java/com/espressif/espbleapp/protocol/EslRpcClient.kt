package com.espressif.espbleapp.protocol

import com.espressif.espbleapp.data.ApStatus
import com.espressif.espbleapp.data.HelloInfo
import com.espressif.espbleapp.data.LogLine
import com.espressif.espbleapp.data.OrphanBond
import com.espressif.espbleapp.data.ScannedTag
import com.espressif.espbleapp.data.TagRecord
import com.espressif.espbleapp.data.TaskKind
import com.espressif.espbleapp.data.TaskRecord
import com.espressif.espbleapp.data.TaskStatus
import com.espressif.espbleapp.transport.ApConnectionState
import com.espressif.espbleapp.transport.ApTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class EslRpcException(val code: String, message: String) : Exception(message)

class EslRpcClient(
    private val transport: ApTransport,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val flightMutex = Mutex()
    private val listMutex = Mutex()
    // Serialize publishing snapshots with disconnects, provision ACKs and unsolicited events.
    // Never hold this lock across a transport call.
    private val stateLock = Any()
    @Volatile private var session = 0L
    private var provisionRevision = 0L
    private val earlyProvisionEvents = mutableListOf<IncomingMessage.Event>()
    private val _inventorySession = MutableStateFlow<Long?>(null)
    @Volatile
    private var pending: Pair<String, CompletableDeferred<IncomingMessage.RpcResponse>>? = null
    private val seq = AtomicLong(1)

    private val _hello = MutableStateFlow<HelloInfo?>(null)
    private val _apStatus = MutableStateFlow(ApStatus())
    private val _tags = MutableStateFlow<List<TagRecord>>(emptyList())
    private val _scannedTags = MutableStateFlow<List<ScannedTag>>(emptyList())
    private val _selectedIndex = MutableStateFlow(0)
    private val _tasks = MutableStateFlow<List<TaskRecord>>(emptyList())
    private val _logs = MutableStateFlow<List<LogLine>>(emptyList())
    private val _events = MutableSharedFlow<IncomingMessage.Event>(extraBufferCapacity = 64)

    val helloInfo: StateFlow<HelloInfo?> = _hello.asStateFlow()
    val apStatus: StateFlow<ApStatus> = _apStatus.asStateFlow()
    val tags: StateFlow<List<TagRecord>> = _tags.asStateFlow()
    val inventorySession: StateFlow<Long?> = _inventorySession.asStateFlow()
    val scannedTags: StateFlow<List<ScannedTag>> = _scannedTags.asStateFlow()
    val selectedIndex: StateFlow<Int> = _selectedIndex.asStateFlow()
    val tasks: StateFlow<List<TaskRecord>> = _tasks.asStateFlow()
    val logs: StateFlow<List<LogLine>> = _logs.asStateFlow()
    val events: SharedFlow<IncomingMessage.Event> = _events.asSharedFlow()
    val connectionState: StateFlow<ApConnectionState> = transport.connectionState

    private var collectorJob: Job? = null
    private var connectionJob: Job? = null

    fun start() {
        if (collectorJob != null) return
        collectorJob = scope.launch {
            transport.incomingLines.collect { line ->
                handleIncoming(line)
            }
        }
        connectionJob = scope.launch {
            var initialization: Job? = null
            transport.connectionState.collect { state ->
                if (state == ApConnectionState.Ready) {
                    initialization = launch { onTransportReady() }
                } else if (initialization != null) {
                    initialization?.cancel()
                    initialization = null
                    clearSession("disconnected")
                }
            }
        }
    }

    private fun clearSession(reason: String) = synchronized(stateLock) {
        session++
        _inventorySession.value = null
        _tags.value = emptyList()
        _selectedIndex.value = 0
        _apStatus.value = ApStatus()
        _hello.value = null
        clearScannedTags()
        earlyProvisionEvents.clear()
        clearPending(EslRpcException(EslErrors.NOT_CONNECTED, reason))
    }

    private fun requireSession(expected: Long) {
        if (session != expected || connectionState.value != ApConnectionState.Ready) {
            throw EslRpcException(EslErrors.NOT_CONNECTED, "disconnected")
        }
    }

    /** Hello only refreshes status; ESL/PAwR recovery starts independently on the AP. */
    private suspend fun onTransportReady() {
        try {
            hello()
            getApStatus()
            listTags()
            appendLog("I", "transport ready: hello + status refreshed")
        } catch (t: Throwable) {
            appendLog("E", "transport ready failed: ${t.message}")
        }
    }

    fun stop() {
        collectorJob?.cancel()
        collectorJob = null
        connectionJob?.cancel()
        connectionJob = null
        clearSession("stopped")
    }

    private fun clearScannedTags() {
        _scannedTags.value = emptyList()
    }

    private fun upsertScannedTag(tag: ScannedTag) {
        val now = System.currentTimeMillis()
        val fresh = _scannedTags.value.filter { now - it.lastSeenMs < SCANNED_TAG_MAX_AGE_MS }
        val updated = fresh
            .filterNot { it.bleAddr.equals(tag.bleAddr, ignoreCase = true) } + tag
        _scannedTags.value = updated.sortedByDescending { it.rssi }
    }

    suspend fun hello(
        client: String = "esl_ap_controller",
        clientVer: String = "0.1.0",
    ): HelloInfo {
        val current = session
        val data = request(
            op = "hello",
            data = buildJsonObject {
                put("client", client)
                put("client_ver", clientVer)
            },
        )
        val info = HelloInfo(
            protocol = data.string("protocol"),
            fwVer = data.string("fw_ver"),
            deviceName = data.string("device_name"),
            maxChunk = data.int("max_chunk", 256),
            maxLine = data.int("max_line", 512),
            encrypted = data.bool("encrypted"),
            capabilities = data["capabilities"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                .orEmpty(),
        )
        synchronized(stateLock) {
            requireSession(current)
            _hello.value = info
        }
        return info
    }

    suspend fun transportPing(nonce: String = "ping"): JsonObject =
        request(op = "ping", data = buildJsonObject { put("nonce", nonce) })

    suspend fun getApStatus(): ApStatus {
        val current = session
        val data = esl(EslCommands.GET_AP_STATUS)
        val orphans = data["orphan_bonds"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el.jsonObject
            OrphanBond(
                addr = o.string("addr"),
                addrType = o.int("addr_type"),
                firstSeenUptimeMs = o.long("first_seen_uptime_ms"),
            )
        }
        val status = ApStatus(
            started = data.bool("started"),
            scanning = data.bool("scanning"),
            pawrActive = data.bool("pawr_active"),
            tagCount = data.int("tag_count"),
            selectedIndex = data.int("selected_index"),
            phoneLink = data.string("phone_link", "connected"),
            lastError = data["last_error"]?.let {
                if (it is JsonPrimitive && it.contentOrNull != null && it.content != "null") {
                    it.content
                } else {
                    null
                }
            },
            bootId = data.string("boot_id"),
            recoveryPhase = data.string("recovery_phase", "unknown"),
            health = data.string("health", "unknown"),
            retryable = data["retryable"]?.let { data.bool("retryable") },
            errorCode = data["error_code"]?.jsonPrimitive?.contentOrNull,
            retryCount = data["retry_count"]?.let { data.int("retry_count") },
            nextRetryUptimeMs = data["next_retry_uptime_ms"]?.let { data.long("next_retry_uptime_ms") },
            recommendedAction = data["recommended_action"]?.jsonPrimitive?.contentOrNull,
            orphanBonds = orphans,
        )
        synchronized(stateLock) {
            requireSession(current)
            _apStatus.value = status
            _selectedIndex.value = status.selectedIndex
        }
        return status
    }

    suspend fun listTags(): List<TagRecord> = listMutex.withLock {
        val current = session
        val revision = synchronized(stateLock) { provisionRevision }
        // Only reconcile requests already accepted before this snapshot started.
        val accepted = _tasks.value.filter { it.isProvision && it.inFlight && it.status != TaskStatus.Pending }
        val paginate = _hello.value?.capabilities?.contains("list-tags-pagination") == true
        val all = mutableListOf<TagRecord>()
        var offset = 0
        var selected = 0
        do {
            requireSession(current)
            val data = if (paginate) {
                esl(EslCommands.LIST_TAGS) {
                    put("offset", JsonPrimitive(offset))
                    put("limit", JsonPrimitive(PAGE_LIMIT))
                }
            } else {
                esl(EslCommands.LIST_TAGS)
            }
            selected = data.int("selected_index", selected)
            val page = data["tags"]?.jsonArray.orEmpty().mapNotNull { el ->
                parseTagRecord(el.jsonObject)
            }
            all += page
            if (!paginate) {
                break
            }
            val next = data.int("next_offset", offset + page.size)
            val total = data.int("total", all.size)
            if (next <= offset || next >= total || page.isEmpty()) {
                break
            }
            offset = next
        } while (true)
        synchronized(stateLock) {
            requireSession(current)
            // A terminal event already cleared the stage and queued a newer snapshot.
            if (revision != provisionRevision) return@withLock _tags.value
            _selectedIndex.value = selected
            _tags.value = all
            _inventorySession.value = current
            reconcileProvisionTasks(accepted, all)
        }
        all
    }

    private fun reconcileProvisionTasks(accepted: List<TaskRecord>, all: List<TagRecord>) {
        for (task in accepted) {
            val tag = all.find { task.provisioning(it) } ?: continue
            val stage = tag.provisionStage
            updateTask(task.id) {
                // Never let a list that started before a newer event roll its state back.
                when {
                    it != task -> it
                    stage != null -> it.copy(status = TaskStatus.Running, detail = stage)
                    tag.reprovisionState == "running" -> it
                    tag.canRetryReprovision -> it.copy(status = TaskStatus.Error, detail = "incomplete")
                    tag.valid && tag.isControllable && (tag.timeSynced || tag.state == "synchronized") &&
                        tag.provisionPhase in listOf("active", "unknown") ->
                        it.copy(status = TaskStatus.Ok, detail = "synchronized")
                    else -> it
                }
            }
        }
    }

    suspend fun cancelProvision(tag: TagRecord): JsonObject {
        require(_hello.value?.supportsCancelProvision == true)
        require(tag.canRetryProvision || tag.canRetryReprovision)
        return esl(EslCommands.CANCEL_PROVISION, tag) {
            put("tag", EspJsonlRpc.tagSelector(tag.eslId, tag.groupId))
        }
    }

    // scan_start/stop complete the GAP operation before replying. They have no command_result.
    suspend fun scanStart(): TaskRecord {
        clearScannedTags()
        return scanCommand(EslCommands.SCAN_START, "Scan start")
    }

    suspend fun scanStop(): TaskRecord = scanCommand(EslCommands.SCAN_STOP, "Scan stop")

    private suspend fun scanCommand(cmd: String, label: String): TaskRecord {
        val task = createTask(TaskKind.Scan, label)
        val data = sendTask(task, cmd) {}
        val result = updateTask(task.id) {
            if (it.inFlight) it.copy(status = TaskStatus.Ok, detail = data.string("status")) else it
        }
        getApStatus()
        return result
    }

    suspend fun retryProvision(tag: TagRecord): TaskRecord {
        require(tag.canRetryProvision)
        return startProvision(tag.bleAddr, tag.addrType, tag.eslId, tag.groupId, reprovision = false, target = tag)
    }

    suspend fun reprovisionTag(tag: TagRecord): TaskRecord {
        if (_hello.value?.supportsReprovision != true) {
            throw EslRpcException(EslErrors.UNSUPPORTED_CMD, "reprovision_tag")
        }
        if (tag.reprovisionState == "running") throw EslRpcException(EslErrors.BUSY, "reprovision in progress")
        require(tag.canReprovision && tag.eslId in 0..254 && tag.groupId in 0..127)
        return startProvision(tag.bleAddr, tag.addrType, tag.eslId, tag.groupId, reprovision = true, target = tag)
    }

    suspend fun provisionTag(
        bleAddr: String,
        addrType: Int = 0,
        eslId: Int? = null,
        groupId: Int? = null,
    ): TaskRecord = startProvision(bleAddr, addrType, eslId, groupId, reprovision = false)

    private suspend fun startProvision(
        bleAddr: String, addrType: Int, eslId: Int?, groupId: Int?, reprovision: Boolean,
        target: TagRecord? = null,
    ): TaskRecord {
        require(bleAddr.isNotBlank())
        val cmd = if (reprovision) EslCommands.REPROVISION_TAG else EslCommands.PROVISION_TAG
        val kind = if (reprovision) TaskKind.Reprovision else TaskKind.Provision
        val task = synchronized(stateLock) {
            if (_tasks.value.any { it.isProvision && it.inFlight } || _tags.value.any { it.provisioning }) {
                throw EslRpcException(EslErrors.BUSY, "provision in progress")
            }
            earlyProvisionEvents.clear()
            createTask(kind, "$kind $bleAddr", eslId, groupId, bleAddr, cmd)
        }
        try {
            val data = esl(cmd, target) {
                put("tag", buildJsonObject {
                    put("ble_addr", bleAddr)
                    put("addr_type", addrType)
                    if (reprovision) {
                        put("esl_id", eslId)
                        put("group_id", groupId)
                    }
                })
                if (!reprovision) {
                    if (eslId != null) put("esl_id", JsonPrimitive(eslId))
                    if (groupId != null) put("group_id", JsonPrimitive(groupId))
                }
            }
            val id = data.int("esl_id", -1)
            val group = data.int("group_id", -1)
            check(data.string("status") == "accepted" && id in 0..254 && group in 0..127 &&
                (eslId == null || eslId == id) && (groupId == null || groupId == group)) {
                "Invalid provision acknowledgement"
            }
            return synchronized(stateLock) {
                val result = updateTask(task.id) {
                    if (it.status != TaskStatus.Pending) it else it.copy(
                        tagEslId = id, tagGroupId = group,
                        status = TaskStatus.Accepted, detail = data.string("provision_stage"),
                    )
                }
                if (!result.inFlight) return@synchronized result
                // Only the ACK identifies the allocated IDs. Replay in arrival order.
                earlyProvisionEvents.forEach { handleProvisionEvent(it) }
                earlyProvisionEvents.clear()
                _tasks.value.first { it.id == task.id }
            }
        } catch (t: Throwable) {
            synchronized(stateLock) {
                if (_tasks.value.any { it.id == task.id && it.inFlight }) earlyProvisionEvents.clear()
                failTask(task, t)
            }
            refreshProvisionStatus()
            throw t
        }
    }

    suspend fun pingTag(eslId: Int, groupId: Int): TaskRecord =
        acceptedCommand(TaskKind.Ping, "Ping tag $eslId", EslCommands.PING, eslId, groupId)

    suspend fun unassociateTag(tag: TagRecord): TaskRecord =
        acceptedCommand(
            kind = TaskKind.Unassociate,
            label = "Unassociate tag ${tag.eslId}",
            cmd = EslCommands.UNASSOCIATE,
            eslId = tag.eslId,
            groupId = tag.groupId,
            target = tag,
        )

    suspend fun ledControl(
        eslId: Int,
        groupId: Int,
        ledIndex: Int = 0,
        colorRed: Int = 3,
        colorGreen: Int = 0,
        colorBlue: Int = 0,
        brightness: Int = 3,
        repeatType: Int = 1,
        repeatsDuration: Int = 0,
        patternHex: String? = null,
        bitOffPeriod: Int? = null,
        bitOnPeriod: Int? = null,
    ): TaskRecord =
        acceptedCommand(
            kind = TaskKind.LedControl,
            label = "LED tag $eslId",
            cmd = EslCommands.LED_CONTROL,
            eslId = eslId,
            groupId = groupId,
        ) {
            put("led_index", JsonPrimitive(ledIndex))
            put("color_red", JsonPrimitive(colorRed))
            put("color_green", JsonPrimitive(colorGreen))
            put("color_blue", JsonPrimitive(colorBlue))
            put("brightness", JsonPrimitive(brightness))
            put("repeat_type", JsonPrimitive(repeatType))
            put("repeats_duration", JsonPrimitive(repeatsDuration))
            if (patternHex != null) {
                put("pattern", JsonPrimitive(patternHex))
            }
            if (bitOffPeriod != null) {
                put("bit_off_period", JsonPrimitive(bitOffPeriod))
            }
            if (bitOnPeriod != null) {
                put("bit_on_period", JsonPrimitive(bitOnPeriod))
            }
        }

    suspend fun displayImage(
        eslId: Int,
        groupId: Int,
        displayIndex: Int = 0,
        imageIndex: Int = 0,
    ): TaskRecord =
        acceptedCommand(
            kind = TaskKind.DisplayImage,
            label = "Display img=$imageIndex",
            cmd = EslCommands.DISPLAY_IMAGE,
            eslId = eslId,
            groupId = groupId,
        ) {
            put("display_index", JsonPrimitive(displayIndex))
            put("image_index", JsonPrimitive(imageIndex))
        }

    /** Wait on the durable task state so even a result delivered during send is observed. */
    suspend fun awaitResult(task: TaskRecord, timeoutMs: Long = resultTimeout(task.kind)): TaskRecord {
        val completed = withTimeoutOrNull(timeoutMs) {
            tasks.first { list -> list.any { it.id == task.id && !it.inFlight } }.first { it.id == task.id }
        }
        if (completed != null) return completed
        if (task.isProvision && connectionState.value == ApConnectionState.Ready) {
            // Recover a dropped final notification from the AP's committed inventory.
            withTimeoutOrNull(10_000L) {
                try {
                    listTags()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    appendLog("W", "provision confirmation: ${e.message}")
                }
            }
        }
        return updateTask(task.id) {
            if (it.inFlight) it.copy(status = TaskStatus.Timeout, detail = "no result") else it
        }
    }

    suspend fun displayImageAwait(
        eslId: Int,
        groupId: Int,
        displayIndex: Int = 0,
        imageIndex: Int = 0,
        timeoutMs: Long = COMMAND_RESULT_TIMEOUT_MS,
    ): String {
        val result = awaitResult(displayImage(eslId, groupId, displayIndex, imageIndex), timeoutMs)
        if (result.status == TaskStatus.Cancelled) throw EslRpcException(EslErrors.NOT_CONNECTED, result.detail)
        if (result.status == TaskStatus.Timeout && result.detail == "no result") {
            throw EslRpcException(EslErrors.TIMEOUT, "no command_result for display_image esl_id=$eslId")
        }
        return result.status.name.lowercase()
    }

    suspend fun refreshDisplay(eslId: Int, groupId: Int, displayIndex: Int = 0): TaskRecord =
        acceptedCommand(
            kind = TaskKind.RefreshDisplay,
            label = "Refresh display",
            cmd = EslCommands.REFRESH_DISPLAY,
            eslId = eslId,
            groupId = groupId,
        ) {
            put("display_index", JsonPrimitive(displayIndex))
        }

    suspend fun uploadImage(
        imageId: Long,
        version: Long,
        bytes: ByteArray,
        checksumHex: String,
        imageIndex: Int = 0,
        chunkSize: Int = 192,
        format: String = "raw",
    ) {
        require(imageId in 1..Int.MAX_VALUE) { "image_id out of AP int32 range: $imageId" }
        require(version in 1..Int.MAX_VALUE) { "version out of AP int32 range: $version" }
        require(imageIndex in 0..3) { "image_index out of range: $imageIndex" }
        val task = createTask(TaskKind.UploadImage, "Upload image $imageId slot=$imageIndex")
        try {
            esl(EslCommands.UPLOAD_IMAGE_BEGIN) {
                put("image_id", JsonPrimitive(imageId))
                put("version", JsonPrimitive(version))
                put("data_len", JsonPrimitive(bytes.size))
                put("checksum", JsonPrimitive(checksumHex))
                put("format", JsonPrimitive(format))
            }
            sendUploadPayload(
                bytes = bytes,
                chunkSize = chunkSize,
                onProgress = { offset ->
                    updateTask(task.id) {
                        it.copy(
                            status = TaskStatus.Running,
                            detail = "uploaded $offset/${bytes.size}",
                        )
                    }
                },
            ) { offset, chunk ->
                val b64 = android.util.Base64.encodeToString(chunk, android.util.Base64.NO_WRAP)
                esl(EslCommands.UPLOAD_IMAGE_CHUNK) {
                    put("image_id", JsonPrimitive(imageId))
                    put("version", JsonPrimitive(version))
                    put("offset", JsonPrimitive(offset))
                    put("data", JsonPrimitive(b64))
                }
            }
            // AP store_runtime uses upload_image_end.image_index as the authoritative Tag slot.
            esl(EslCommands.UPLOAD_IMAGE_END) {
                put("image_id", JsonPrimitive(imageId))
                put("version", JsonPrimitive(version))
                put("image_index", JsonPrimitive(imageIndex))
            }
            updateTask(task.id) { it.copy(status = TaskStatus.Ok, detail = "stored slot=$imageIndex") }
        } catch (t: Throwable) {
            updateTask(task.id) {
                it.copy(status = TaskStatus.Error, detail = t.message ?: "upload failed")
            }
            throw t
        }
    }

    suspend fun transferImageToTag(
        eslId: Int,
        groupId: Int,
        imageId: Long,
        imageIndex: Int = 0,
    ): TaskRecord =
        acceptedCommand(
            kind = TaskKind.TransferImage,
            label = "OTS transfer image_id=$imageId",
            cmd = EslCommands.TRANSFER_IMAGE_TO_TAG,
            eslId = eslId,
            groupId = groupId,
        ) {
            put("image_id", JsonPrimitive(imageId))
            put("image_index", JsonPrimitive(imageIndex))
        }

    suspend fun uploadBadgeImage(
        imageId: Long,
        slotIndex: Int,
        dest: String,
        bytes: ByteArray,
        crc32Hex: String,
        chunkSize: Int = 192,
    ) {
        require(imageId in 1..Int.MAX_VALUE) { "image_id out of AP int32 range: $imageId" }
        require(slotIndex in 0..3) { "slot_index out of range: $slotIndex" }
        require(dest == "ap" || dest == "tag") { "dest must be ap or tag: $dest" }
        require(bytes.size == 480 * 480 * 2) { "badge image must be 460800 bytes" }
        val task = createTask(TaskKind.UploadImage, "Upload badge dest=$dest image $imageId slot=$slotIndex")
        try {
            esl(EslCommands.UPLOAD_BADGE_IMAGE_BEGIN) {
                put("image_id", JsonPrimitive(imageId))
                put("slot_index", JsonPrimitive(slotIndex))
                put("dest", JsonPrimitive(dest))
                put("data_len", JsonPrimitive(bytes.size))
                put("crc32", JsonPrimitive(crc32Hex))
                put("width", JsonPrimitive(480))
                put("height", JsonPrimitive(480))
            }
            sendUploadPayload(
                bytes = bytes,
                chunkSize = chunkSize,
                onProgress = { offset ->
                    updateTask(task.id) {
                        it.copy(status = TaskStatus.Running, detail = "uploaded $offset/${bytes.size}")
                    }
                },
            ) { offset, chunk ->
                val b64 = android.util.Base64.encodeToString(chunk, android.util.Base64.NO_WRAP)
                esl(EslCommands.UPLOAD_BADGE_IMAGE_CHUNK) {
                    put("image_id", JsonPrimitive(imageId))
                    put("offset", JsonPrimitive(offset))
                    put("data_b64", JsonPrimitive(b64))
                }
            }
            esl(EslCommands.UPLOAD_BADGE_IMAGE_END) {
                put("image_id", JsonPrimitive(imageId))
            }
            updateTask(task.id) { it.copy(status = TaskStatus.Ok, detail = "stored slot=$slotIndex") }
        } catch (t: Throwable) {
            updateTask(task.id) {
                it.copy(status = TaskStatus.Error, detail = t.message ?: "badge upload failed")
            }
            throw t
        }
    }

    suspend fun transferBadgeImageToTag(
        eslId: Int,
        groupId: Int,
        imageId: Long,
        slotIndex: Int = 0,
        local: Boolean = false,
    ): TaskRecord =
        acceptedCommand(
            kind = TaskKind.TransferImage,
            label = "Transfer badge image_id=$imageId",
            cmd = EslCommands.TRANSFER_BADGE_IMAGE_TO_TAG,
            eslId = eslId,
            groupId = groupId,
        ) {
            put("image_id", JsonPrimitive(imageId))
            put("slot_index", JsonPrimitive(slotIndex))
            if (local) put("local", JsonPrimitive(true))
        }

    suspend fun listBadgeImages(): JsonObject = esl(EslCommands.LIST_BADGE_IMAGES)

    private suspend fun acceptedCommand(
        kind: TaskKind,
        label: String,
        cmd: String,
        eslId: Int,
        groupId: Int,
        target: TagRecord? = null,
        extra: MutableMap<String, kotlinx.serialization.json.JsonElement>.() -> Unit = {},
    ): TaskRecord {
        val task = createTask(kind, label, eslId, groupId, command = cmd)
        sendTask(task, cmd, target) {
            put("tag", EspJsonlRpc.tagSelector(eslId, groupId))
            extra()
        }
        return updateTask(task.id) {
            if (it.status == TaskStatus.Pending) it.copy(status = TaskStatus.Accepted, detail = "accepted") else it
        }
    }

    private suspend fun sendTask(
        task: TaskRecord,
        cmd: String,
        target: TagRecord? = null,
        builder: MutableMap<String, kotlinx.serialization.json.JsonElement>.() -> Unit,
    ): JsonObject = try {
        esl(cmd, target, builder)
    } catch (t: Throwable) {
        failTask(task, t)
        throw t
    }

    private fun failTask(task: TaskRecord, cause: Throwable) {
        val status = when {
            cause is CancellationException -> TaskStatus.Cancelled
            cause is EslRpcException && cause.code == EslErrors.TIMEOUT -> TaskStatus.Timeout
            else -> TaskStatus.Error
        }
        updateTask(task.id) {
            if (it.inFlight) it.copy(status = status, detail = cause.message.orEmpty()) else it
        }
    }

    private suspend fun sendUploadPayload(
        bytes: ByteArray,
        chunkSize: Int,
        onProgress: (Int) -> Unit,
        sendChunk: suspend (offset: Int, chunk: ByteArray) -> Unit,
    ) {
        if (_hello.value?.supportsRawUpload == true) {
            onProgress(0)
            transport.sendBytes(bytes, onProgress)
            onProgress(bytes.size)
            return
        }
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + chunkSize, bytes.size)
            sendChunk(offset, bytes.copyOfRange(offset, end))
            offset = end
            onProgress(offset)
        }
    }

    private suspend fun esl(
        cmd: String,
        target: TagRecord? = null,
        builder: MutableMap<String, kotlinx.serialization.json.JsonElement>.() -> Unit = {},
    ): JsonObject {
        val map = mutableMapOf<String, kotlinx.serialization.json.JsonElement>(
            "cmd" to JsonPrimitive(cmd),
        )
        map.builder()
        return request(op = "esl", data = JsonObject(map), target = target)
    }

    private suspend fun request(
        op: String,
        data: JsonObject,
        timeoutMs: Long = 5_000,
        target: TagRecord? = null,
    ): JsonObject {
        val current = session
        val id = "req-${seq.getAndIncrement()}"
        val req = RpcRequest(id = id, op = op, data = data)
        val response: IncomingMessage.RpcResponse = flightMutex.withLock {
            // Register before sending. A fast AP can reply synchronously, and
            // a disconnect during the write must not block the next hello.
            val waiter = CompletableDeferred<IncomingMessage.RpcResponse>()
            pending = id to waiter
            try {
                withTimeout(timeoutMs) {
                    appendLog("D", "rpc send op=$op id=$id")
                    withContext(Dispatchers.Main.immediate) {
                        requireSession(current)
                        val cmd = data.string("cmd")
                        if (op == "esl" && cmd != EslCommands.GET_AP_STATUS && cmd != EslCommands.LIST_TAGS &&
                            _inventorySession.value != current
                        ) throw EslRpcException(EslErrors.NOT_READY, "Refresh the Tag list first")
                        // ID-only commands must still refer to the record the user confirmed.
                        if (target != null && (target !in _tags.value || target.provisioning)) {
                            throw EslRpcException(EslErrors.TAG_NOT_FOUND, "Tag changed, refresh and try again")
                        }
                        if (target != null && (cmd == EslCommands.UNASSOCIATE || cmd == EslCommands.CANCEL_PROVISION) &&
                            _tasks.value.any { it.provisioning(target) }
                        ) throw EslRpcException(EslErrors.BUSY, "provision in progress")
                        transport.sendLine(req.toJsonLine())
                    }
                    waiter.await()
                }
            } catch (_: TimeoutCancellationException) {
                throw EslRpcException(EslErrors.TIMEOUT, "sync timeout for $id")
            } finally {
                pending = null
            }
        }
        appendLog("D", "rpc ok op=$op id=$id")
        if (!response.ok) {
            throw EslRpcException(response.error ?: EslErrors.INTERNAL, response.error ?: "rpc failed")
        }
        return response.data
    }

    private fun handleIncoming(line: String) {
        val msg = try {
            EspJsonlRpc.parseIncoming(line)
        } catch (t: Throwable) {
            appendLog("E", "parse failed: ${t.message} line=${line.take(120)}")
            return
        }
        when (msg) {
            is IncomingMessage.RpcResponse -> {
                val current = pending
                if (current != null && current.first == msg.id && current.second.complete(msg)) {
                    appendLog("D", "rpc rx id=${msg.id} ok=${msg.ok}")
                } else {
                    appendLog("W", "unmatched rpc response id=${msg.id}")
                }
            }
            is IncomingMessage.Event -> {
                scope.launch { _events.emit(msg) }
                handleEvent(msg)
            }
            is IncomingMessage.Unsolicited -> appendLog("D", "unsolicited: ${msg.raw}")
        }
    }

    private fun handleEvent(event: IncomingMessage.Event) {
        when (event.name) {
            EslEvents.LOG -> appendLog(
                event.raw.string("level", "I"),
                event.raw.string("msg", event.raw.toString()),
            )
            EslEvents.COMMAND_RESULT -> {
                val cmd = event.raw.string("cmd")
                val status = event.raw.string("status")
                val tag = event.raw.obj("tag") ?: return
                val eslId = tag.int("esl_id", -1)
                val groupId = tag.int("group_id", -1)
                val apDisplayed = event.raw.boolOrNull("ap_displayed")
                updateMatching(cmd, eslId, groupId) { task ->
                    task.copy(
                        status = when (status) {
                            "ok" -> TaskStatus.Ok
                            "timeout" -> TaskStatus.Timeout
                            else -> TaskStatus.Error
                        },
                        detail = event.raw.string("message", status),
                        apDisplayed = apDisplayed,
                    )
                }
                appendLog("I", "command_result cmd=$cmd group=$groupId id=$eslId status=$status ap_displayed=$apDisplayed")
                if (cmd == EslCommands.UNASSOCIATE) {
                    scope.launch {
                        try {
                            listTags()
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            EslEvents.IMAGE_TRANSFER_PROGRESS, EslEvents.BADGE_TRANSFER_PROGRESS -> {
                val offset = event.raw.int("offset")
                // The AP reports offset 0 as soon as it starts connecting to the Tag.
                if (offset <= 0) return
                val total = event.raw.int("total")
                val cmd = if (event.name == EslEvents.BADGE_TRANSFER_PROGRESS) {
                    EslCommands.TRANSFER_BADGE_IMAGE_TO_TAG
                } else EslCommands.TRANSFER_IMAGE_TO_TAG
                // Older progress reports have no group. Terminal results always require both IDs.
                val group = event.raw.int("group_id", -1).takeIf { it >= 0 }
                updateMatching(cmd, event.raw.int("esl_id", -1), group) {
                    it.copy(status = TaskStatus.Running, detail = "$offset/$total")
                }
            }
            EslEvents.IMAGE_UPLOADED -> appendLog("I", "image_uploaded ${event.raw}")
            EslEvents.BADGE_IMAGE_UPLOADED -> appendLog("I", "badge_image_uploaded ${event.raw}")
            EslEvents.SCAN_RESULT -> {
                val addr = event.raw.string("ble_addr")
                if (addr.isNotBlank()) {
                    upsertScannedTag(
                        ScannedTag(
                            bleAddr = addr,
                            addrType = event.raw.int("addr_type"),
                            rssi = event.raw.int("rssi"),
                            associated = event.raw.bool("associated"),
                            lastSeenMs = System.currentTimeMillis(),
                        ),
                    )
                }
                appendLog(
                    "I",
                    "scan $addr rssi=${event.raw.int("rssi")} associated=${event.raw.bool("associated")}",
                )
            }
            EslEvents.TAG_STATE_CHANGED -> {
                appendLog("I", "tag_state ${event.raw}")
                val state = event.raw.string("state")
                if (state == "updating") {
                    // Associated Tags enter Updating when the encrypted ACL is ready.
                    val target = event.raw.obj("tag") ?: event.raw
                    val id = target.int("esl_id", -1)
                    val group = target.int("group_id", -1)
                    for (cmd in listOf(EslCommands.TRANSFER_IMAGE_TO_TAG, EslCommands.TRANSFER_BADGE_IMAGE_TO_TAG)) {
                        updateMatching(cmd, id, group) {
                            if (it.status == TaskStatus.Running) it else it.copy(status = TaskStatus.Running, detail = state)
                        }
                    }
                }
                if (state == "synchronized" || state == "unassociated") {
                    scope.launch {
                        try {
                            listTags()
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            EslEvents.PROVISION_PROGRESS, EslEvents.PROVISION_COMPLETE, EslEvents.PROVISION_FAILED ->
                synchronized(stateLock) { handleProvisionEvent(event) }
            EslEvents.AP_STATUS_CHANGED -> appendLog("I", "ap_status_changed")
            EslEvents.RECOVERY_SUMMARY_CHANGED -> {
                appendLog(
                    "I",
                    "recovery_summary phase=${event.raw.string("recovery_phase")} health=${event.raw.string("health")}",
                )
                scope.launch {
                    try {
                        getApStatus()
                        listTags()
                    } catch (_: Throwable) {
                    }
                }
            }
            EslEvents.TAG_RECOVERY_CHANGED -> {
                appendLog("I", "tag_recovery_changed slot=${event.raw.int("slot")}")
                scope.launch {
                    try {
                        listTags()
                    } catch (_: Throwable) {
                    }
                }
            }
            else -> appendLog("D", "event ${event.name}")
        }
    }

    // Called under stateLock, including when replaying events received before the ACK.
    private fun handleProvisionEvent(event: IncomingMessage.Event) {
        if (connectionState.value != ApConnectionState.Ready) return
        val addr = event.raw.string("ble_addr")
        val cmd = event.raw.string("cmd", EslCommands.PROVISION_TAG)
        val id = event.raw.int("esl_id", -1)
        val group = event.raw.int("group_id", -1)
        val reason = event.raw.string("reason")
        val stage = event.raw.string("stage")
        val legacyFailure = event.name == EslEvents.PROVISION_FAILED && "cmd" !in event.raw &&
            "esl_id" !in event.raw && "group_id" !in event.raw
        if (addr.isBlank() || (cmd != EslCommands.PROVISION_TAG && cmd != EslCommands.REPROVISION_TAG) ||
            (!legacyFailure && (id !in 0..254 || group !in 0..127))
        ) return

        val task = _tasks.value.firstOrNull { it.isProvision && it.inFlight }
        if (task != null) {
            if (task.command != cmd || !task.tagBleAddr.equals(addr, ignoreCase = true)) return
            if (task.status == TaskStatus.Pending) {
                earlyProvisionEvents.add(event)
                return
            }
            if (!legacyFailure && (task.tagEslId != id || task.tagGroupId != group)) return
            updateTask(task.id) {
                when {
                    !it.inFlight -> it
                    event.name == EslEvents.PROVISION_COMPLETE -> it.copy(status = TaskStatus.Ok, detail = "synchronized")
                    event.name == EslEvents.PROVISION_FAILED -> it.copy(status = TaskStatus.Error, detail = reason)
                    else -> it.copy(status = TaskStatus.Running, detail = stage)
                }
            }
        }

        // A reconnect can restore a running Tag without restoring the original phone task.
        val reprovision = cmd == EslCommands.REPROVISION_TAG
        val progress = event.name == EslEvents.PROVISION_PROGRESS
        _tags.update { tags ->
            tags.map { tag ->
                val matches = tag.bleAddr.equals(addr, ignoreCase = true) &&
                    (legacyFailure || (tag.eslId == id && tag.groupId == group)) &&
                    (if (tag.provisioning) (tag.reprovisionState == "running") == reprovision else task != null)
                when {
                    !matches -> tag
                    progress -> if (tag.provisioning && stage.isNotBlank()) tag.copy(provisionStage = stage) else tag
                    event.name == EslEvents.PROVISION_COMPLETE -> tag.copy(
                        provisionStage = null, reprovisionState = null, provisionPhase = "active",
                        quarantineReason = null, failureReason = null,
                        productState = if (tag.isQuarantined) "recovering" else tag.productState,
                    )
                    else -> tag.copy(
                        provisionStage = null, failureReason = reason,
                        reprovisionState = if (reprovision && tag.provisionPhase != "active") "retry" else null,
                    )
                }
            }
        }
        appendLog("I", "${event.name} $addr $stage $reason")
        if (!progress) {
            provisionRevision++
            refreshProvisionStatus()
        }
    }

    private fun refreshProvisionStatus() {
        val current = session
        if (connectionState.value != ApConnectionState.Ready) return
        scope.launch {
            repeat(2) {
                if (session != current || connectionState.value != ApConnectionState.Ready) return@launch
                try {
                    listTags()
                    getApStatus()
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    appendLog("W", "provision refresh: ${e.message}")
                }
            }
        }
    }

    private fun parseTagRecord(o: JsonObject): TagRecord =
        TagRecord(
            bleAddr = o.string("ble_addr"),
            addrType = o.int("addr_type"),
            eslId = o.int("esl_id"),
            groupId = o.int("group_id"),
            eslAddr = o.int("esl_addr"),
            state = o.string("state", "unknown"),
            currentImageIndex = o.int("current_image_index"),
            hasDisplay = o.bool("has_display"),
            hasLed = o.bool("has_led"),
            hasSensor = o.bool("has_sensor"),
            numDisplays = o.int("num_displays"),
            maxImageIndex = o.int("max_image_index"),
            valid = o.bool("valid", true),
            productState = o.string("product_state", "unknown"),
            eslRuntimeState = o.string("esl_runtime_state", "unknown"),
            associated = o.bool("associated"),
            desiredState = o.string("desired_state", "unknown"),
            timeSynced = o.bool("time_synced"),
            recoveryGeneration = o.int("recovery_generation"),
            lastSeenUptimeMs = o.long("last_seen_uptime_ms"),
            retryCount = o.int("retry_count"),
            failureReason = o["failure_reason"]?.let {
                if (it is JsonPrimitive && it.contentOrNull != null && it.content != "null") {
                    it.content
                } else {
                    null
                }
            },
            provisionPhase = o.string("provision_phase", "unknown"),
            reprovisionState = o["reprovision_state"]?.jsonPrimitive?.contentOrNull,
            provisionStage = o["provision_stage"]?.jsonPrimitive?.contentOrNull,
            displayWidth = o["display_width"]?.let { o.int("display_width") },
            displayHeight = o["display_height"]?.let { o.int("display_height") },
            displayType = o["display_type"]?.let { o.int("display_type") },
            quarantineReason = o["quarantine_reason"]?.let {
                if (it is JsonPrimitive && it.contentOrNull != null && it.content != "null") {
                    it.content
                } else {
                    null
                }
            },
            opsHint = o["ops_hint"]?.let {
                if (it is JsonPrimitive && it.contentOrNull != null && it.content != "null") {
                    it.content
                } else {
                    null
                }
            },
        )

    private fun createTask(
        kind: TaskKind,
        label: String,
        eslId: Int? = null,
        groupId: Int? = null,
        bleAddr: String? = null,
        command: String? = null,
    ): TaskRecord {
        val task = TaskRecord(
            id = UUID.randomUUID().toString(),
            kind = kind,
            label = label,
            tagEslId = eslId,
            tagGroupId = groupId,
            tagBleAddr = bleAddr,
            command = command,
        )
        _tasks.update { listOf(task) + it }
        return task
    }

    private fun updateTask(id: String, transform: (TaskRecord) -> TaskRecord): TaskRecord {
        var updated: TaskRecord? = null
        _tasks.update { tasks ->
            tasks.map { task ->
                if (task.id == id) {
                    transform(task).copy(updatedAtMs = System.currentTimeMillis()).also { updated = it }
                } else {
                    task
                }
            }
        }
        return updated ?: throw IllegalStateException("task $id missing")
    }

    private fun updateMatching(cmd: String, eslId: Int, groupId: Int?, transform: (TaskRecord) -> TaskRecord) {
        val target = _tasks.value.singleOrNull {
            it.inFlight && it.command == cmd && !it.isProvision &&
                it.tagEslId == eslId && (groupId == null || it.tagGroupId == groupId)
        } ?: return
        updateTask(target.id) { if (it.inFlight) transform(it) else it }
    }

    private fun appendLog(level: String, message: String) {
        val line = LogLine(level = level, message = message)
        _logs.value = (listOf(line) + _logs.value).take(300)
    }

    private fun clearPending(t: Throwable) {
        _tasks.update { tasks ->
            tasks.map {
                if (it.inFlight) it.copy(status = TaskStatus.Cancelled, detail = "disconnected") else it
            }
        }
        pending?.second?.completeExceptionally(t)
    }

    companion object {
        /** Drop scan results not refreshed within this window. */
        const val SCANNED_TAG_MAX_AGE_MS = 60_000L
        /** Page size when AP advertises list-tags-pagination. */
        private const val PAGE_LIMIT = 2

        // At maximum PAI (81.92 s), submission + response may take three intervals.
        // Provisioning and OTS have separate AP watchdogs including ACL retries and PAST.
        const val COMMAND_RESULT_TIMEOUT_MS = 270_000L

        private fun resultTimeout(kind: TaskKind): Long = when (kind) {
            TaskKind.Provision, TaskKind.Reprovision -> 480_000L
            TaskKind.Unassociate -> 130_000L
            TaskKind.TransferImage -> 660_000L
            else -> COMMAND_RESULT_TIMEOUT_MS
        }
    }
}
