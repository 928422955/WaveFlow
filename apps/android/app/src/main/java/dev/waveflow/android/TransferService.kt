package dev.waveflow.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val CHANNEL = "offline_transfers"
private const val SLOT = "slot"
private const val JOB_ID = 751
private const val NOTICE_ID = 752

/** 每次手动发起下载分配新标识；系统任务只持有标识，不持有请求或账号。 */
internal class TransferSlot(private val app: WaveFlowApp, val network: Network) {
    val id = UUID.randomUUID().toString()
    val ready = CompletableDeferred<Unit>()
    val done = CompletableDeferred<Unit>()
    var publish: ((Notification) -> Unit)? = null
    private var lastUpdate = 0L
    private var worker: UUID? = null

    /** Android 14 起使用用户发起的数据传输任务，旧系统交给前台 Worker。 */
    suspend fun acquire() {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.downloads), NotificationManager.IMPORTANCE_LOW),
        )
        if (Build.VERSION.SDK_INT >= 34) {
            val required = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val job = JobInfo.Builder(JOB_ID, ComponentName(app, TransferService::class.java))
                .setRequiredNetwork(required)
                .setUserInitiated(true)
                .setExtras(PersistableBundle().apply { putString(SLOT, id) })
                .build()
            if (app.getSystemService(JobScheduler::class.java).schedule(job) != JobScheduler.RESULT_SUCCESS) {
                throw DownloadError(R.string.job_failed)
            }
        } else {
            val request = OneTimeWorkRequestBuilder<TransferWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .setInputData(workDataOf(SLOT to id))
                .build()
            worker = request.id
            WorkManager.getInstance(app).enqueue(request)
        }
        if (withTimeoutOrNull(30_000) { ready.await() } == null) {
            throw DownloadError(R.string.job_failed)
        }
    }

    /** 等任务关闭文件后结束通知；还没被系统接收的请求直接撤销。 */
    fun finish() {
        publish = null
        done.complete(Unit)
        if (!ready.isCompleted) {
            if (Build.VERSION.SDK_INT >= 34) {
                app.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
            }
            worker?.let { WorkManager.getInstance(app).cancelWorkById(it) }
        }
    }

    /** 锁屏通知仅显示整体进度，不显示服务器、片名或凭据。 */
    fun notification(percent: Int? = null): Notification {
        val pause = PendingIntent.getBroadcast(
            app, 0, Intent(app, PauseReceiver::class.java).setIdentifier(id), PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(app.getString(R.string.downloading))
            .setContentText(percent?.let { "$it%" })
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent ?: 0, percent == null)
            .addAction(Notification.Action.Builder(null, app.getString(R.string.pause_download), pause).build())
            .build()
    }

    /** 合并高速下载的进度更新，界面仍显示每个百分比。 */
    fun progress(percent: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastUpdate >= 750) {
            publish?.invoke(notification(percent))
            lastUpdate = now
        }
    }
}

class PauseReceiver : BroadcastReceiver() {
    /** 旧通知不能暂停后来发起的传输。 */
    override fun onReceive(context: Context, intent: Intent) {
        val source = (context.applicationContext as WaveFlowApp).source
        if (source.slot?.id == intent.identifier) {
            source.pause()
        }
    }
}

class TransferService : JobService() {
    private var active: TransferSlot? = null

    /** 只接受仍在内存中等待的会话和发起传输的网络。 */
    @RequiresApi(34)
    override fun onStartJob(params: JobParameters): Boolean {
        val source = (application as WaveFlowApp).source
        val slot = source.slot ?: return false
        if (params.extras.getString(SLOT) != slot.id) {
            return false
        }
        if (params.network != slot.network) {
            slot.ready.completeExceptionally(DownloadError(R.string.network_changed))
            return false
        }
        active = slot
        slot.publish = { setNotification(params, NOTICE_ID, it, JOB_END_NOTIFICATION_POLICY_REMOVE) }
        slot.publish?.invoke(slot.notification())
        slot.done.invokeOnCompletion {
            if (active === slot) {
                active = null
                jobFinished(params, false)
            }
        }
        slot.ready.complete(Unit)
        return true
    }

    /** 系统中止时保留断点，禁止系统回网后自行续传。 */
    override fun onStopJob(params: JobParameters): Boolean {
        val slot = active ?: return false
        if (params.extras.getString(SLOT) == slot.id) {
            active = null
            slot.publish = null
            val source = (application as WaveFlowApp).source
            if (source.slot === slot) {
                source.interrupt()
            }
        }
        return false
    }
}

class TransferWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    /** 低版本系统在前台通知就绪后开始写文件；进程重启不会恢复旧登录态。 */
    override suspend fun doWork(): Result = withContext(Dispatchers.Main.immediate) {
        val app = applicationContext as WaveFlowApp
        val source = app.source
        val slot = source.slot ?: return@withContext Result.success()
        if (slot.id != inputData.getString(SLOT)) {
            return@withContext Result.success()
        }
        try {
            setForeground(ForegroundInfo(NOTICE_ID, slot.notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
            slot.publish = { notification ->
                if (Build.VERSION.SDK_INT < 33 ||
                    app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                ) {
                    app.getSystemService(NotificationManager::class.java).notify(NOTICE_ID, notification)
                }
            }
            slot.ready.complete(Unit)
            slot.done.await()
            Result.success()
        } finally {
            withContext(NonCancellable) {
                if (source.slot === slot && !slot.done.isCompleted) {
                    source.interrupt()
                }
            }
        }
    }
}
