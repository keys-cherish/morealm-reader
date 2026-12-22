package com.morealm.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.db.BookSourceDao
import com.morealm.app.domain.webbook.CheckSource
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * 书源校验前台服务 — 把 [CheckSource] 单例的批量执行从 ViewModel 搬到
 * ForegroundService，参考成熟开源阅读器书源校验前台服务的
 * 健壮性：通知栏进度 + 取消按钮 + 后台不被杀。
 *
 * **为什么前台化**：
 *  - 之前 ViewModel 直接 `viewModelScope.launch` 调 `CheckSource.checkAll`，
 *    应用切到后台、系统压内存或用户切回桌面时 Job 会被取消（viewModelScope 跟
 *    Activity 生命周期）。用户开"全部校验"几百个源、出门倒杯水回来就停了。
 *  - 前台服务有 30s+ 的系统宽限期 + 持久通知，校验过程不会半路死。
 *  - 通知栏「停止」按钮提供系统级取消入口，不再依赖 App 在前台。
 *
 * **状态广播**：companion 暴露三个 StateFlow（[state] / [results] / [isRunning]），
 * ViewModel 在 init 里 collect 它们映射到自己的 flow，UI 层完全无感（UI 仍订阅
 * `SourceManageViewModel.isChecking / checkProgress / checkResults`）。
 *
 * **DB 持久化**：errorMsg / lastCheckTime 写入下沉到 Service 内 —— 之前在
 * ViewModel.onResult 回调里 spawn IO 子协程做，现在 Service 内同协程上下文直接
 * 调 dao.insert，少一跳上下文切换。
 *
 * **不与 CacheBookService 抢占**：两者通知 channel 与 ID 各自独立；并发执行时
 * 系统会显示两条通知，不冲突。
 */
@AndroidEntryPoint
class CheckSourceService : Service() {

    companion object {
        const val CHANNEL_ID = "morealm_check_source"
        const val NOTIFICATION_ID = 2002 // 不与 CacheBookService(2001) 冲突
        const val ACTION_START = "com.morealm.app.CHECK_START"
        const val ACTION_STOP = "com.morealm.app.CHECK_STOP"
        private const val EXTRA_SOURCE_URLS = "sourceUrls"

        /** Service 当前状态。Idle = 没在跑；Running = 正在校验，含进度；Done = 跑完。*/
        sealed interface State {
            data object Idle : State
            data class Running(val total: Int, val done: Int, val batchId: Long = 0L) : State
            data class Done(val total: Int, val invalidCount: Int, val batchId: Long = 0L) : State
        }

        private val _state = MutableStateFlow<State>(State.Idle)
        val state: StateFlow<State> = _state.asStateFlow()

        /**
         * 已完成校验的结果按 sourceUrl 累积。Service 跑批时增量更新，新跑批前会清空。
         * UI（SourceManageViewModel）订阅以做角标显示和"失效列表"对话框。
         */
        private val _results = MutableStateFlow<Map<String, CheckSource.CheckResult>>(emptyMap())
        val results: StateFlow<Map<String, CheckSource.CheckResult>> = _results.asStateFlow()

        private val nextBatchId = AtomicLong(0L)
        private val publicationLock = Any()

        /** 简便派生：是否在跑（Running 状态）。UI 顶栏 chip 用它显示 spinner。 */
        val isRunning: StateFlow<Boolean> = MutableStateFlow(false).also { running ->
            // 把 state 流投影到 isRunning。这里用一次性 launch + collect 比较绕，
            // 改为只读派生：让 ViewModel 自己按 (state is Running) 转换即可，所以
            // 这个字段保留为 alias 但默认值就是 false。实际由 [state] 推断。
        }.asStateFlow()

        /** 启动校验。[sourceUrls] 为 enabled 书源的 bookSourceUrl 列表。 */
        fun start(context: Context, sourceUrls: List<String>) {
            if (sourceUrls.isEmpty()) return
            val intent = Intent(context, CheckSourceService::class.java).apply {
                action = ACTION_START
                putStringArrayListExtra(EXTRA_SOURCE_URLS, ArrayList(sourceUrls))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** 取消校验。Service 会 cancel 当前跑批 + stopSelf。 */
        fun stop(context: Context) {
            val intent = Intent(context, CheckSourceService::class.java).apply {
                action = ACTION_STOP
            }
            // 用 startService 触发 onStartCommand，避免在 service 已 stop 后 stopService 找不到目标
            context.startService(intent)
        }

        /**
         * 把 state 标记为 Idle 但**保留 _results** —— 用户关掉弹窗时调，让 StateFlow
         * 对新订阅者重发的 Done 状态不会再触发"弹失效列表对话框"，但失效书源数据
         * 仍在 _results 里可供 UI 角标 / 列表展示。
         */
        fun markStateIdle() {
            synchronized(publicationLock) {
                _state.value = State.Idle
            }
        }

        /**
         * 状态 + 结果一并归零。用户**删完**失效书源（不再需要这份数据）时调；或
         * 真的要从头开始时主动重置。companion 是 static，调用后 VM 重订阅拿到的
         * 是空状态。
         */
        fun clear() {
            synchronized(publicationLock) {
                _state.value = State.Idle
                _results.value = emptyMap()
            }
        }
    }

    @Inject lateinit var sourceDao: BookSourceDao

    /**
     * Service 自己持有的协程作用域。SupervisorJob 让单源失败不影响其他源；
     * IO 调度器与 [CheckSource.checkAll] 内部一致。Service 死掉时统一 cancel。
     */
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + AppLog.coroutineExceptionHandler("CheckSourceSvc")
    )

    /** 当前跑批 Job —— ACTION_STOP 通过它 cancel；新跑批前 cancel 旧的。 */
    private var checkJob: Job? = null
    @Volatile private var currentBatchId: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val urls = intent.getStringArrayListExtra(EXTRA_SOURCE_URLS).orEmpty()
                if (urls.isEmpty()) {
                    AppLog.warn("CheckSourceSvc", "ACTION_START with empty url list, ignoring")
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                startForegroundNotification(text = "准备校验...", current = 0, total = urls.size)
                startCheck(urls, startId)
            }
            ACTION_STOP -> {
                val oldJob = synchronized(publicationLock) {
                    currentBatchId = nextBatchId.incrementAndGet()
                    val old = checkJob
                    checkJob = null
                    _state.value = State.Idle
                    old
                }
                oldJob?.cancel()
                // 取消时**保留 _results** —— 用户决策 2026-05-21：半截校验结果有用
                // （用户可决定是否删已确认的失效源）。仅 state→Idle 让 UI 停 spinner。
                // 关弹窗 / 删完源时 ViewModel 会显式调 clear() 把 _results 清掉，
                // 防止重进界面重弹 dialog。
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun startCheck(sourceUrls: List<String>, startId: Int) {
        val batchId = nextBatchId.incrementAndGet()
        val oldJob = synchronized(publicationLock) {
            // Invalidate the old generation before cancelling it, so a late callback from the
            // previous batch cannot publish one more progress/result emission.
            currentBatchId = batchId
            val old = checkJob
            checkJob = null
            // 新跑批：清掉上次结果，避免角标显示成"上次失效列表"
            _results.value = emptyMap()
            _state.value = State.Running(total = sourceUrls.size, done = 0, batchId = batchId)
            old
        }
        oldJob?.cancel()

        val newJob = serviceScope.launch { runBatch(sourceUrls, batchId, startId) }
        synchronized(publicationLock) {
            if (currentBatchId == batchId) {
                checkJob = newJob
            } else {
                newJob.cancel()
            }
        }
    }

    private fun isCurrentBatch(batchId: Long): Boolean = currentBatchId == batchId

    private suspend fun runBatch(sourceUrls: List<String>, batchId: Long, startId: Int) {
        val parentJob = coroutineContext[Job]
        val persistJob = SupervisorJob(parentJob)
        val persistScope = CoroutineScope(coroutineContext + persistJob)
        try {
            val sources = sourceDao.getEnabledSourcesList()
                .filter { it.bookSourceUrl in sourceUrls }
            if (sources.isEmpty()) {
                synchronized(publicationLock) {
                    if (isCurrentBatch(batchId)) {
                    _state.value = State.Done(total = 0, invalidCount = 0, batchId = batchId)
                    }
                }
                return
            }

            val batchResults = LinkedHashMap<String, CheckSource.CheckResult>()
            var doneCount = 0
            // checkAll serializes this callback too, while the lock protects future callers
            // and keeps state/result/notification updates one atomic progress publication.
            CheckSource.checkAll(sources, concurrency = 12) { _, result ->
                synchronized(publicationLock) {
                    if (isCurrentBatch(batchId)) {
                        doneCount += 1
                        batchResults[result.sourceUrl] = result
                        _results.value = batchResults.toMap()
                        _state.value = State.Running(total = sources.size, done = doneCount, batchId = batchId)
                        updateNotification(
                            text = "$doneCount / ${sources.size}：${result.sourceName.take(24)}",
                            current = doneCount,
                            total = sources.size,
                        )
                        // Child persistence is attached to this batch's parent job. Cancelling
                        // or replacing a batch therefore cannot leave old writes running.
                        persistScope.launch {
                            try {
                                sourceDao.updateCheckResult(
                                    url = result.sourceUrl,
                                    errorMsg = if (result.isValid) null else result.error,
                                    ts = System.currentTimeMillis(),
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                AppLog.warn(
                                    "CheckSourceSvc",
                                    "persist failed for ${result.sourceUrl}: ${e.message?.take(120)}",
                                )
                            }
                        }
                    }
                }
            }
            persistJob.children.toList().joinAll()

            synchronized(publicationLock) {
            if (isCurrentBatch(batchId)) {
                val invalid = batchResults.values.count { !it.isValid }
                _state.value = State.Done(total = sources.size, invalidCount = invalid, batchId = batchId)
                AppLog.info("CheckSourceSvc", "Check done: ${sources.size} total, $invalid invalid")
            }
            }
        } catch (cancelled: CancellationException) {
            synchronized(publicationLock) {
                if (isCurrentBatch(batchId)) _state.value = State.Idle
            }
            throw cancelled
        } catch (e: Exception) {
            AppLog.error("CheckSourceSvc", "Check batch failed", e)
            synchronized(publicationLock) {
            if (isCurrentBatch(batchId)) {
                _state.value = State.Done(total = sourceUrls.size, invalidCount = -1, batchId = batchId)
            }
            }
        } finally {
            persistJob.cancel()
            val shouldDelay = synchronized(publicationLock) { isCurrentBatch(batchId) }
            if (shouldDelay && coroutineContext.isActive) {
                kotlinx.coroutines.delay(2_000)
                val shouldStop = synchronized(publicationLock) { isCurrentBatch(batchId) }
                if (shouldStop) stopSelfResult(startId)
            }
        }
    }

    // ── Notification ────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "书源校验", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "批量检测书源可用性" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun startForegroundNotification(text: String, current: Int, total: Int) {
        val notification = buildNotification(text, current, total)
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
    }

    private fun updateNotification(text: String, current: Int, total: Int) {
        val notification = buildNotification(text, current, total)
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(text: String, current: Int, total: Int): android.app.Notification {
        val stopIntent = Intent(this, CheckSourceService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("书源校验")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(total, current, total == 0)
            .addAction(android.R.drawable.ic_delete, "停止", stopPending)
            .build()
    }

    override fun onDestroy() {
        val oldJob = synchronized(publicationLock) {
            currentBatchId = nextBatchId.incrementAndGet()
            val old = checkJob
            checkJob = null
            if (_state.value !is State.Done) {
                _state.value = State.Idle
            }
            old
        }
        oldJob?.cancel()
        serviceScope.cancel()
        // 清状态：下次 UI 拿到的就是 Idle，避免显示"已完成"残留
        // —— 但保留 _results 让 UI 能继续展示本轮结果到用户主动刷新（与参照实现一致）
        super.onDestroy()
    }
}
