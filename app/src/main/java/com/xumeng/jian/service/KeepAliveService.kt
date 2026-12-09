package com.xumeng.jian.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.xumeng.jian.MainActivity
import com.xumeng.jian.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 前常驻保活服务。
 *
 * 为什么需要它：这个应用要同时托管生图后端（SDXL / DiT）与文本后端
 * （llama-server 子进程）。两者都是长时间占用 CPU 的重任务，普通后台进程
 * 在国产 ROM 上几分钟就会被回收。
 *
 * 四层叠加，任何一层失效还有下一层：
 * 1. startForeground + 常驻通知 —— 提升到前台进程，不给系统随便杀的理由
 * 2. PARTIAL_WAKE_LOCK —— 屏幕熄灭时 CPU 不休眠，子进程不会被冻结
 * 3. 1x1 透明悬浮窗 —— 有可见窗口的进程在厂商 ROM 的杀进程名单里排名靠后
 * 4. START_STICKY + 守护协程 —— 被杀了自动拉起，子进程挂了自动重启
 */
class KeepAliveService : Service() {

    companion object {
        private const val TAG = "KeepAlive"
        private const val CHANNEL_ID = "xumeng_keepalive"
        private const val NOTIFICATION_ID = 0x9A01

        const val ACTION_START = "com.xumeng.jian.action.KEEPALIVE_START"
        const val ACTION_STOP = "com.xumeng.jian.action.KEEPALIVE_STOP"

        /** 守护循环间隔：20 秒足够快，又不至于自己耗电 */
        private const val GUARD_INTERVAL_MS = 20_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, KeepAliveService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, KeepAliveService::class.java).apply {
                    action = ACTION_STOP
                },
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var guardJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var floatingDot: FloatingDotManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        floatingDot = FloatingDotManager(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                goForeground()
                acquireWakeLock()
                floatingDot.show()
                startGuardLoop()
                isRunning = true
            }
        }
        // 被系统杀掉后自动重建，这是保活的最后一层
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.keepalive_channel_name),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = getString(R.string.keepalive_channel_desc)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.keepalive_title))
            .setContentText(getString(R.string.keepalive_text))
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()
    }

    private fun goForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+ 必须声明类型；这里用 specialUse，因为本服务做的事情
            // 既不是数据同步也不是媒体播放，而是维持本地推理后端的生命周期。
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "xumeng:inference",
        ).apply {
            setReferenceCounted(false)
            // 不设超时：超时会让锁自动释放，保活就形同虚设。
            // 释放时机由 onDestroy 与手动停止控制。
            acquire()
        }
        Log.i(TAG, "wake lock acquired")
    }

    private fun startGuardLoop() {
        if (guardJob?.isActive == true) return
        guardJob = scope.launch {
            while (isActive) {
                try {
                    ensureBackendsAlive()
                } catch (e: Exception) {
                    Log.w(TAG, "guard loop error: ${e.message}")
                }
                delay(GUARD_INTERVAL_MS)
            }
        }
    }

    /**
     * 检查各后端存活。生图后端由 BackendService 自己管，这里只负责：
     * 1. 悬浮窗被系统移除时重新挂上
     * 2. LLM 子进程不在时拉起
     */
    private suspend fun ensureBackendsAlive() {
        if (!floatingDot.isAttached()) {
            Log.i(TAG, "floating dot lost, re-attaching")
            floatingDot.show()
        }

        if (LlmRuntime.shouldAutoStart && !LlmRuntime.isServerAlive()) {
            Log.i(TAG, "llama-server not alive, restarting")
            LlmRuntime.startServer(this)
        }
    }

    private fun shutdown() {
        isRunning = false
        guardJob?.cancel()
        guardJob = null
        floatingDot.hide()
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        Log.i(TAG, "keepalive shut down")
    }

    override fun onDestroy() {
        shutdown()
        scope.cancel()
        super.onDestroy()
    }
}
