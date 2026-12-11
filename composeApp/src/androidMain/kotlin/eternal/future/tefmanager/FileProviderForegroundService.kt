package eternal.future.tefmanager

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
import androidx.core.app.NotificationCompat
import eternal.future.tefmanager.utils.AppLogger

/*******************************************************************************
 * TEFManager - FileProviderForegroundService
 * Copyright (C) 2026 eternalfuture-e38299
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Author: eternalfuture-e38299
 * GitHub: https://github.com/eternalfuture-e38299
 * Created: 2026/2/27
 *******************************************************************************/

/**
 * 文件服务常驻进程，保证 FileProvider 在游戏运行期间始终可被调用。
 *
 * 与 Termux 的做法保持一致：
 * - 前台服务 + 不可划掉的常驻通知（重要性 LOW，不打扰）
 * - 可选的部分唤醒锁，避免息屏/切后台时进程被冻结
 * - 提示用户关闭电池优化，退出常驻通知即可停止
 */
class FileProviderForegroundService : Service() {
    companion object {
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "file_provider_service"

        const val ACTION_STOP = "eternal.future.tefmanager.action.STOP_FILE_SERVICE"
        const val ACTION_TOGGLE_WAKE_LOCK = "eternal.future.tefmanager.action.TOGGLE_WAKE_LOCK"

        private const val PREFS = "keep_alive"
        private const val KEY_WAKE_LOCK = "wake_lock_enabled"
        private const val KEY_BATTERY_PROMPTED = "battery_optimization_prompted"

        private const val WAKE_LOCK_TAG = "TEFManager::FileService"

        /** 启动服务（不会重复创建实例，provider 与进程同生共死，无需重启） */
        fun start(context: Context) {
            val intent = Intent(context, FileProviderForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun isWakeLockEnabled(context: Context): Boolean =
            prefs(context).getBoolean(KEY_WAKE_LOCK, true)

        private fun setWakeLockEnabled(context: Context, enabled: Boolean) =
            prefs(context).edit().putBoolean(KEY_WAKE_LOCK, enabled).apply()

        /** 电池优化提示只自动弹一次，之后交给设置页里的入口 */
        fun wasBatteryPrompted(context: Context): Boolean =
            prefs(context).getBoolean(KEY_BATTERY_PROMPTED, false)

        fun markBatteryPrompted(context: Context) =
            prefs(context).edit().putBoolean(KEY_BATTERY_PROMPTED, true).apply()

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS, MODE_PRIVATE)
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // 系统给我们 5 秒进入前台，先做这个再干别的
        startForegroundCompat()
        if (isWakeLockEnabled(this)) acquireWakeLock()
        AppLogger.d("FileProviderForegroundService created, batteryOptimizationIgnored=${isBatteryOptimizationIgnored()}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AppLogger.d("Stop requested from notification")
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_WAKE_LOCK -> {
                val enable = wakeLock == null
                setWakeLockEnabled(this, enable)
                if (enable) acquireWakeLock() else releaseWakeLock()
                updateNotification()
                return START_STICKY
            }
        }

        // provider 是无状态的，被系统回收后重建即可继续服务，所以用 STICKY
        return START_STICKY
    }

    override fun onDestroy() {
        AppLogger.d("FileProviderForegroundService destroyed")
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------ 前台通知

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.file_service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = getString(R.string.file_service_channel_desc)
            channel.setShowBadge(false)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, FileProviderForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val wakeIntent = PendingIntent.getService(
            this, 2,
            Intent(this, FileProviderForegroundService::class.java).setAction(ACTION_TOGGLE_WAKE_LOCK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val holdingWakeLock = wakeLock != null
        val wakeActionText = getString(
            if (holdingWakeLock) R.string.file_service_action_wake_unlock
            else R.string.file_service_action_wake_lock
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.file_service_notification_title))
            .setContentText(
                getString(
                    if (holdingWakeLock) R.string.file_service_notification_text_wakelock
                    else R.string.file_service_notification_text
                )
            )
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(contentIntent)
            .addAction(0, wakeActionText, wakeIntent)
            .addAction(0, getString(R.string.file_service_action_stop), stopIntent)
            .build()
    }

    // ------------------------------------------------------------------ 唤醒锁

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
            AppLogger.d("Wake lock acquired")
        } catch (e: Exception) {
            AppLogger.w("Failed to acquire wake lock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
            AppLogger.d("Wake lock released")
        }
        wakeLock = null
    }

    // ------------------------------------------------------------------ 电池优化

    private fun isBatteryOptimizationIgnored(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }
}
