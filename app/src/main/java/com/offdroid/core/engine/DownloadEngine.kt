package com.offdroid.core.engine

import com.offdroid.core.model.EngineSettings
import com.offdroid.core.model.EngineSnapshot
import com.offdroid.core.model.TaskPhase
import com.offdroid.core.model.TaskRecord
import com.offdroid.core.model.TaskView
import com.offdroid.core.model.WindowState
import com.offdroid.core.model.downloadedBytes
import com.offdroid.core.protocol.CancelGroup
import com.offdroid.core.protocol.HttpProtocol
import com.offdroid.core.protocol.ProtocolHandler
import com.offdroid.core.rate.RateLimiter
import com.offdroid.core.schedule.WindowEvaluator
import com.offdroid.core.store.DownloadStore
import com.offdroid.core.store.SettingsStore
import com.offdroid.core.store.StorageException
import com.offdroid.core.store.TaskRepository
import com.offdroid.core.util.FileNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.ZoneId
import java.util.UUID
import kotlin.random.Random

class EngineException(
    val code: String,
    message: String,
    val httpStatus: Int = 400,
) : Exception(message)

class DownloadEngine(
    private val repository: TaskRepository,
    private val settingsStore: SettingsStore,
    private val store: DownloadStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val nanoClock: () -> Long = System::nanoTime,
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
    private val random: Random = Random.Default,
    protocols: Map<String, ProtocolHandler>? = null,
) {
    private val limiter = RateLimiter(nanoClock)
    private val handlers: Map<String, ProtocolHandler> = protocols ?: run {
        val http = HttpProtocol()
        mapOf("http" to http, "https" to http)
    }
    private val runner = TaskRunner(store, limiter, handlers, clock, random)

    private val _snapshot = MutableStateFlow(EngineSnapshot(nowEpochMs = clock()))
    val snapshot: StateFlow<EngineSnapshot> = _snapshot.asStateFlow()

    private val startLock = Any()
    private var channel: Channel<Msg>? = null
    private var loopJob: Job? = null

    private var tickerJob: Job? = null
    private var wakeJob: Job? = null
    private var initialized = false
    private var settings = EngineSettings()
    private val tasks = LinkedHashMap<String, TaskRecord>()
    private val active = LinkedHashMap<String, ActiveTask>()
    private val speeds = HashMap<String, Long>()
    private val samples = HashMap<String, Sample>()
    private var tokenSeq = 0L
    private var lastWindow = WindowState(open = true, nextBoundaryEpochMs = null)

    @Volatile
    private var networkAvailable = true

    suspend fun start() {
        val ready = CompletableDeferred<Unit>()
        val ch = Channel<Msg>(Channel.UNLIMITED)
        synchronized(startLock) {
            if (loopJob?.isActive == true) return
            channel = ch
            loopJob = scope.launch(Dispatchers.Default) { runLoop(ch, ready) }
        }
        ready.await()
    }

    suspend fun stop() {
        val ch = channel ?: return
        val job = loopJob ?: return
        if (!job.isActive) return
        val done = CompletableDeferred<Unit>()
        ch.send(Msg.Stop(done))
        done.await()
        job.join()
        synchronized(startLock) {
            if (loopJob === job) {
                loopJob = null
                channel = null
            }
        }
    }

    fun updateNetwork(available: Boolean) {
        networkAvailable = available
        channel?.trySend(Msg.Wake)
    }

    fun wake() {
        channel?.trySend(Msg.Wake)
    }

    suspend fun addTask(url: String, fileName: String?): TaskView = submit {
        addTaskInternal(url, fileName)
    }

    suspend fun pauseTask(id: String): TaskView = submit {
        pauseInternal(id)
    }

    suspend fun resumeTask(id: String): TaskView = submit {
        resumeInternal(id)
    }

    suspend fun retryTask(id: String): TaskView = submit {
        retryInternal(id)
    }

    suspend fun deleteTask(id: String, deleteFile: Boolean) = submit {
        deleteInternal(id, deleteFile)
    }

    suspend fun updateSettings(newSettings: EngineSettings): EngineSnapshot = submit {
        updateSettingsInternal(newSettings)
    }

    private suspend fun <T> submit(block: suspend () -> T): T {
        val ch = channel
        val job = loopJob
        if (ch == null || job?.isActive != true) {
            throw EngineException("not_running", "服务尚未启动", 409)
        }
        val done = CompletableDeferred<T>()
        ch.send(Msg.Run {
            try {
                done.complete(block())
            } catch (error: Throwable) {
                done.completeExceptionally(error)
            }
        })
        return done.await()
    }

    private suspend fun runLoop(ch: Channel<Msg>, ready: CompletableDeferred<Unit>) {
        try {
            tasks.clear()
            val loadedSettings = settingsStore.load()
            settings = if (runCatching { validateSettings(loadedSettings) }.isSuccess) {
                loadedSettings
            } else {
                EngineSettings()
            }
            limiter.setRate(settings.maxBps)
            val now = clock()
            for (loaded in repository.loadAll()) {
                var record = loaded
                if (record.phase == TaskPhase.RUNNING || record.phase == TaskPhase.FINALIZING) {
                    record = record.copy(phase = TaskPhase.QUEUED, updatedAt = now)
                    persist(record)
                }
                tasks[record.id] = record
            }
            initialized = true
            reconcile()
            ready.complete(Unit)
        } catch (error: Throwable) {
            initialized = false
            ready.completeExceptionally(error)
            return
        }

        var stopping = false
        for (message in ch) {
            when (message) {
                is Msg.Run -> message.block()
                is Msg.TaskExited -> handleTaskExited(message)
                Msg.Tick -> handleTick()
                Msg.Wake -> reconcile()
                is Msg.Stop -> {
                    handleStop()
                    message.done.complete(Unit)
                    stopping = true
                }
            }
            if (stopping) break
        }
    }

    private suspend fun handleStop() {
        tickerJob?.cancelAndJoin()
        tickerJob = null
        wakeJob?.cancelAndJoin()
        wakeJob = null
        for (task in active.values.toList()) {
            stopActive(task)
        }
        active.clear()
        speeds.clear()
        samples.clear()
        initialized = false
        val now = clock()
        val window = WindowEvaluator.evaluate(now, settings.windows, zoneProvider())
        lastWindow = window
        publish(now, window)
    }

    private suspend fun addTaskInternal(url: String, fileName: String?): TaskView {
        val cleanUrl = validateUrl(url)
        val now = clock()
        val name = if (!fileName.isNullOrBlank()) FileNames.sanitize(fileName) else FileNames.fromUrl(cleanUrl)
        val record = TaskRecord(
            id = UUID.randomUUID().toString(),
            url = cleanUrl,
            fileName = name,
            createdAt = now,
            updatedAt = now,
        )
        tasks[record.id] = record
        persist(record)
        reconcile()
        return viewOf(tasks.getValue(record.id), active[record.id], lastWindow, now)
    }

    private suspend fun pauseInternal(id: String): TaskView {
        val record = tasks[id] ?: throw notFound()
        if (record.phase == TaskPhase.COMPLETED || record.phase == TaskPhase.FAILED) {
            throw EngineException("invalid_state", "当前状态无法暂停", 409)
        }
        if (record.phase == TaskPhase.FINALIZING) {
            throw EngineException("invalid_state", "文件正在保存，暂时无法暂停", 409)
        }
        val running = active[id]
        if (running != null) stopActive(running)
        if (tasks.getValue(id).phase == TaskPhase.COMPLETED) {
            reconcile()
            return viewOf(tasks.getValue(id), active[id], lastWindow, clock())
        }
        val now = clock()
        val updated = tasks.getValue(id).copy(
            userPaused = true,
            phase = TaskPhase.QUEUED,
            retryAtEpochMs = null,
            error = null,
            updatedAt = now,
        )
        tasks[id] = updated
        persist(updated)
        reconcile()
        return viewOf(tasks.getValue(id), active[id], lastWindow, now)
    }

    private suspend fun resumeInternal(id: String): TaskView {
        val record = tasks[id] ?: throw notFound()
        if (record.phase == TaskPhase.COMPLETED || record.phase == TaskPhase.FAILED) {
            throw EngineException("invalid_state", "当前状态无法继续", 409)
        }
        if (!record.userPaused) {
            return viewOf(record, active[id], lastWindow, clock())
        }
        val now = clock()
        val updated = record.copy(
            userPaused = false,
            retryAtEpochMs = null,
            error = null,
            phase = TaskPhase.QUEUED,
            updatedAt = now,
        )
        tasks[id] = updated
        persist(updated)
        reconcile()
        return viewOf(tasks.getValue(id), active[id], lastWindow, now)
    }

    private suspend fun retryInternal(id: String): TaskView {
        val record = tasks[id] ?: throw notFound()
        if (active.containsKey(id)) throw EngineException("invalid_state", "任务正在运行", 409)
        if (record.phase != TaskPhase.FAILED && record.retryAtEpochMs == null) {
            throw EngineException("invalid_state", "当前状态无法重试", 409)
        }
        val now = clock()
        val updated = record.copy(
            phase = TaskPhase.QUEUED,
            userPaused = false,
            error = null,
            retryAtEpochMs = null,
            attempt = 0,
            updatedAt = now,
        )
        tasks[id] = updated
        persist(updated)
        reconcile()
        return viewOf(tasks.getValue(id), active[id], lastWindow, now)
    }

    private suspend fun deleteInternal(id: String, deleteFile: Boolean) {
        val record = tasks[id] ?: throw notFound()
        val running = active[id]
        var completedDuringCancel: String? = null
        if (running != null) {
            running.control.cancelAll()
            running.job.cancelAndJoin()
            completedDuringCancel = running.run.completedLocation
            active.remove(id)
            speeds.remove(id)
            samples.remove(id)
        }

        var latest = tasks[id] ?: record
        if (completedDuringCancel != null && latest.phase != TaskPhase.COMPLETED && running != null) {
            val finishedAt = clock()
            latest = taskRecordFromRun(latest, running.run, completedDuringCancel, finishedAt)
            tasks[id] = latest
            persist(latest)
        }

        if (deleteFile) {
            val location = latest.finalLocation
            if (!location.isNullOrBlank() && latest.phase == TaskPhase.COMPLETED) {
                try {
                    store.deleteExport(location)
                } catch (error: StorageException) {
                    reconcile()
                    throw EngineException("delete_failed", error.message ?: "删除文件失败", 500)
                }
            }
        }
        runCatching { store.deletePart(id) }
        tasks.remove(id)
        runCatching { repository.delete(id) }
        reconcile()
    }

    private suspend fun updateSettingsInternal(newSettings: EngineSettings): EngineSnapshot {
        validateSettings(newSettings)
        settingsStore.save(newSettings)
        settings = newSettings
        limiter.setRate(newSettings.maxBps)
        reconcile()
        return _snapshot.value
    }

    private suspend fun reconcile() {
        if (!initialized) return
        val now = clock()
        val window = WindowEvaluator.evaluate(now, settings.windows, zoneProvider())
        lastWindow = window

        for (task in active.values.toList()) {
            val record = tasks[task.taskId] ?: continue
            if (record.userPaused || !window.open || !networkAvailable) {
                stopActive(task)
            }
        }

        var runningCount = active.size
        if (window.open && networkAvailable) {
            val ordered = tasks.values
                .filter { it.phase == TaskPhase.QUEUED && !it.userPaused }
                .sortedBy { it.createdAt }
            for (record in ordered) {
                if (runningCount >= MAX_CONCURRENT_TASKS) break
                if (active.containsKey(record.id)) continue
                val retryAt = record.retryAtEpochMs
                if (retryAt != null && retryAt > now) continue
                launchTask(record)
                runningCount += 1
            }
        }

        manageTicker()
        scheduleWake(now, window)
        publish(now, window)
    }

    private suspend fun launchTask(record: TaskRecord) {
        val ch = channel ?: return
        val now = clock()
        val token = ++tokenSeq
        val run = RunState(record)
        val control = CancelGroup()
        val connections = settings.connectionsPerTask
        val updated = record.copy(
            phase = TaskPhase.RUNNING,
            error = null,
            updatedAt = now,
        )
        tasks[record.id] = updated
        persist(updated)

        lateinit var job: Job
        job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val outcome = runner.run(updated, run, control, connections)
            ch.send(Msg.TaskExited(record.id, token, outcome))
        }
        val task = ActiveTask(record.id, token, run, control, job)
        active[record.id] = task
        samples[record.id] = Sample(run.downloaded(), nanoClock())
        job.start()
    }

    private suspend fun stopActive(task: ActiveTask) {
        task.control.cancelAll()
        task.job.cancelAndJoin()
        if (active[task.taskId] !== task) return
        active.remove(task.taskId)
        speeds.remove(task.taskId)
        samples.remove(task.taskId)
        val record = tasks[task.taskId] ?: return
        val now = clock()
        val location = task.run.completedLocation
        val updated = if (location != null) {
            task.run.asRecord(record, now).copy(
                phase = TaskPhase.COMPLETED,
                completedAt = now,
                finalLocation = location,
                finalName = task.run.completedName,
                error = null,
                retryAtEpochMs = null,
                attempt = 0,
                userPaused = false,
                updatedAt = now,
            )
        } else {
            task.run.asRecord(record, now).copy(
                phase = TaskPhase.QUEUED,
                retryAtEpochMs = null,
                error = null,
                updatedAt = now,
            )
        }
        tasks[task.taskId] = updated
        persist(updated)
    }

    private fun taskRecordFromRun(
        record: TaskRecord,
        run: RunState,
        location: String,
        now: Long,
    ): TaskRecord = run.asRecord(record, now).copy(
        phase = TaskPhase.COMPLETED,
        completedAt = now,
        finalLocation = location,
        finalName = run.completedName,
        error = null,
        retryAtEpochMs = null,
        attempt = 0,
        userPaused = false,
        updatedAt = now,
    )

    private suspend fun handleTaskExited(message: Msg.TaskExited) {
        val task = active[message.taskId] ?: return
        if (task.token != message.token) return
        active.remove(message.taskId)
        speeds.remove(message.taskId)
        samples.remove(message.taskId)
        val record = tasks[message.taskId] ?: return
        val now = clock()
        val base = task.run.asRecord(record, now)
        val updated = when (val outcome = message.outcome) {
            is TaskOutcome.Completed -> base.copy(
                phase = TaskPhase.COMPLETED,
                completedAt = now,
                finalLocation = outcome.finalLocation,
                finalName = outcome.finalName,
                error = null,
                retryAtEpochMs = null,
                attempt = 0,
                userPaused = false,
                updatedAt = now,
            )

            is TaskOutcome.Retry -> base.copy(
                phase = TaskPhase.QUEUED,
                error = outcome.message,
                retryAtEpochMs = outcome.retryAtEpochMs,
                attempt = record.attempt + 1,
                updatedAt = now,
            )

            is TaskOutcome.Failed -> base.copy(
                phase = TaskPhase.FAILED,
                error = outcome.message,
                retryAtEpochMs = null,
                updatedAt = now,
            )
        }
        tasks[message.taskId] = updated
        persist(updated)
        reconcile()
    }

    private suspend fun handleTick() {
        val now = clock()
        val nano = nanoClock()
        val window = WindowEvaluator.evaluate(now, settings.windows, zoneProvider())
        if (window.open != lastWindow.open) {
            reconcile()
            return
        }
        val newSpeeds = HashMap<String, Long>()
        for ((id, task) in active) {
            val bytes = task.run.downloaded()
            val previous = samples[id]
            val previousBytes = previous?.bytes ?: bytes
            val previousNanos = previous?.nanos ?: nano
            val elapsed = (nano - previousNanos).coerceAtLeast(1L)
            val instant = ((bytes - previousBytes).coerceAtLeast(0L) * 1_000_000_000L) / elapsed
            val old = speeds[id]
            val smoothed = if (old == null) instant else (old * 3L + instant) / 4L
            newSpeeds[id] = smoothed
            samples[id] = Sample(bytes, nano)

            val record = tasks[id] ?: continue
            val updated = task.run.asRecord(record, now).copy(
                phase = if (task.run.finalizing) TaskPhase.FINALIZING else TaskPhase.RUNNING,
                updatedAt = now,
            )
            tasks[id] = updated
            persist(updated)
        }
        speeds.clear()
        speeds.putAll(newSpeeds)
        lastWindow = window
        publish(now, window)
    }

    private fun manageTicker() {
        val ch = channel
        if (active.isNotEmpty()) {
            if (tickerJob?.isActive != true && ch != null) {
                tickerJob = scope.launch(Dispatchers.Default) {
                    while (isActive) {
                        delay(1_000L)
                        ch.trySend(Msg.Tick)
                    }
                }
            }
        } else {
            tickerJob?.cancel()
            tickerJob = null
            speeds.clear()
        }
    }

    private fun scheduleWake(now: Long, window: WindowState) {
        wakeJob?.cancel()
        wakeJob = null
        var next: Long? = window.nextBoundaryEpochMs
        for (record in tasks.values) {
            if (record.phase != TaskPhase.QUEUED || record.userPaused) continue
            val retryAt = record.retryAtEpochMs ?: continue
            if (retryAt > now && (next == null || retryAt < next)) next = retryAt
        }
        val wakeAt = next ?: return
        val ch = channel ?: return
        val waitMs = (wakeAt - now).coerceAtLeast(1L)
        wakeJob = scope.launch(Dispatchers.Default) {
            delay(waitMs + 20L)
            ch.trySend(Msg.Wake)
        }
    }

    private fun publish(now: Long, window: WindowState) {
        val views = tasks.values
            .sortedBy { it.createdAt }
            .map { viewOf(it, active[it.id], window, now) }
        _snapshot.value = EngineSnapshot(
            running = initialized,
            windowActive = window.open,
            nextBoundaryEpochMs = window.nextBoundaryEpochMs,
            nowEpochMs = now,
            currentBps = speeds.values.sum(),
            settings = settings,
            tasks = views,
        )
    }

    private fun viewOf(
        record: TaskRecord,
        task: ActiveTask?,
        window: WindowState,
        now: Long,
    ): TaskView {
        val status = when {
            record.phase == TaskPhase.COMPLETED -> "completed"
            record.phase == TaskPhase.FAILED -> "failed"
            record.userPaused -> "paused"
            task != null && record.phase == TaskPhase.FINALIZING -> "saving"
            task != null -> "downloading"
            !window.open -> "waiting_window"
            !networkAvailable -> "waiting_network"
            record.retryAtEpochMs != null && record.retryAtEpochMs > now -> "retrying"
            else -> "queued"
        }
        val segments = record.segments
        val done = segments.count { it.end >= 0L && it.position >= it.end }
        return TaskView(
            id = record.id,
            url = record.url,
            fileName = record.fileName,
            status = status,
            phase = record.phase,
            userPaused = record.userPaused,
            bytesDownloaded = record.downloadedBytes(),
            totalBytes = record.totalBytes,
            speedBps = if (record.phase == TaskPhase.COMPLETED || record.phase == TaskPhase.FAILED) 0L else (speeds[record.id] ?: 0L),
            error = record.error,
            retryAtEpochMs = record.retryAtEpochMs,
            createdAt = record.createdAt,
            completedAt = record.completedAt,
            resumable = record.resumable,
            segmentsDone = done,
            segmentsTotal = segments.size,
            finalName = record.finalName,
        )
    }

    private suspend fun persist(record: TaskRecord) {
        runCatching { repository.upsert(record) }
    }

    private fun validateUrl(raw: String): String {
        val url = raw.trim()
        if (url.isEmpty() || url.length > 2048) {
            throw EngineException("invalid_url", "请输入有效的下载地址", 400)
        }
        val parsed = url.toHttpUrlOrNull()
            ?: throw EngineException("invalid_url", "下载地址格式不正确", 400)
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            throw EngineException("invalid_url", "目前只支持 http 和 https 链接", 400)
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            throw EngineException("invalid_url", "暂不支持在链接中携带用户名和密码", 400)
        }
        return url
    }

    private fun validateSettings(value: EngineSettings) {
        if (value.maxBps < 0L || value.maxBps > 10L * 1024L * 1024L * 1024L) {
            throw EngineException("invalid_settings", "限速数值超出范围", 400)
        }
        if (value.connectionsPerTask !in 1..8) {
            throw EngineException("invalid_settings", "每个任务的线程数必须在 1 到 8 之间", 400)
        }
        WindowEvaluator.validate(value.windows)?.let {
            throw EngineException("invalid_settings", it, 400)
        }
    }

    private fun notFound() = EngineException("not_found", "任务不存在", 404)

    private class ActiveTask(
        val taskId: String,
        val token: Long,
        val run: RunState,
        val control: CancelGroup,
        val job: Job,
    )

    private data class Sample(val bytes: Long, val nanos: Long)

    private sealed interface Msg {
        data class Run(val block: suspend () -> Unit) : Msg
        data class TaskExited(
            val taskId: String,
            val token: Long,
            val outcome: TaskOutcome,
        ) : Msg

        data class Stop(val done: CompletableDeferred<Unit>) : Msg
        data object Tick : Msg
        data object Wake : Msg
    }

    companion object {
        const val MAX_CONCURRENT_TASKS = 3
    }
}
