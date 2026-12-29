package com.asny374.twsair3pro.bluetooth

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.asny374.twsair3pro.ui.MainActivity

/**
 * 前台服务保连接（connectedDevice 类型）。
 * - 合并重复 ACL 接收器：服务内不再单独注册 ACL BroadcastReceiver（统一由 GaiaClient / AclWakeReceiver 按目标 MAC 过滤）；
 * - 断连且无重连计划时立即退出前台服务，不整夜常驻；
 * - 进程被系统重启（intent == null）时触发 restoreAfterProcessRestart 恢复上次耳机连接。
 */
class ConnService : Service() {

    companion object {
        private const val CHANNEL_ID = "conn"
        private const val NOTIF_ID = 1

        fun hasNotificationPermission(c: Context): Boolean =
            Build.VERSION.SDK_INT < 33 ||
                c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        fun needsNotificationPermission(c: Context): Boolean =
            Build.VERSION.SDK_INT >= 33 && !hasNotificationPermission(c)
    }

    private var inForeground = false
    private var lastNotifText = ""
    private var warnedNoNotifPerm = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val g = GaiaClient.get(this)
        if (intent == null) {
            g.log("ConnService 被系统重启（进程恢复），尝试重建连接")
            g.restoreAfterProcessRestart("START_STICKY")
        }
        val hasActivePlan = g.st.connected || g.st.connecting || g.st.reconnecting
        if (!g.fgService() || g.isManualDisconnect() || !hasActivePlan) {
            // 若是通过 startForegroundService 拉起，须先满足前台契约再停，避免 Android 12+ 抛异常崩溃
            if (intent != null && !inForeground) {
                startForegroundProtected(g)
            }
            if (inForeground) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                inForeground = false
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundProtected(g)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun startForegroundProtected(g: GaiaClient): Boolean {
        return try {
            val st = g.st
            val text = when {
                st.usable -> "耳机连接保持中"
                st.connecting -> "耳机连接中…"
                st.reconnecting -> "等待耳机回来"
                else -> "等待耳机连接"
            }
            if (inForeground && text == lastNotifText) {
                return true
            }
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "耳机连接", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val open = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pi = PendingIntent.getActivity(
                this, 0, open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            if (needsNotificationPermission(this) && !warnedNoNotifPerm) {
                warnedNoNotifPerm = true
                g.log("通知权限未授予，前台服务通知不显示（请在 App 内允许通知）")
            }
            val n = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("TWS 轻控")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, n)
            }
            inForeground = true
            lastNotifText = text
            g.clearFgFailed()
            true
        } catch (e: Exception) {
            g.log("startForeground 失败，停前台服务: $e")
            g.markFgFailed()
            false
        }
    }

    override fun onDestroy() {
        inForeground = false
        super.onDestroy()
    }
}
