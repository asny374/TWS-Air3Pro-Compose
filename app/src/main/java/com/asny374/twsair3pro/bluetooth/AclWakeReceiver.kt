package com.asny374.twsair3pro.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * 唯一的 ACTION_ACL_CONNECTED 接收器（条目 3、4）：
 * - 已与 GaiaClient 动态接收器合并（GaiaClient 不再重复注册 ACTION_ACL_CONNECTED），避免进程存活时双份并存；
 * - 统一按 targetMac + lastMac 口径过滤（切换新耳机尚未握手完成时也能正确匹配）；
 * - 尊重保活开关：用户关闭保活且应用在后台/冷启动时不自动拉起连接；
 * - 校验已配对状态与底层 ACL 真实连接态，防止其他应用伪造显式 Intent 消耗重连预算。
 */
class AclWakeReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val dev: BluetoothDevice = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        } ?: return

        val prefs = context.applicationContext.getSharedPreferences("tws", Context.MODE_PRIVATE)
        if (prefs.getBoolean("manualDisconnect", false)) return

        val existing = GaiaClient.peek()
        val fgServiceOn = prefs.getBoolean("fgService", true)
        val appInForeground = existing?.isAppForeground() == true
        if (!fgServiceOn && !appInForeground) {
            return
        }

        val targetMac = existing?.currentTargetMac().orEmpty()
            .ifBlank { prefs.getString("targetMac", "").orEmpty() }
        val lastMac = prefs.getString("lastMac", "").orEmpty()
        if (!GaiaClient.shouldHandleAclDevice(targetMac = targetMac, lastMac = lastMac, incomingMac = dev.address)) {
            return
        }

        val bonded = try {
            dev.bondState == BluetoothDevice.BOND_BONDED
        } catch (_: SecurityException) {
            false
        }
        if (!bonded) return

        // 反伪造校验：若系统 API 明确返回该设备当前未处于 ACL 连接态，拒绝伪造广播
        if (GaiaClient.probeDeviceAclConnected(dev) == false) return

        GaiaClient.get(context).handleAclIntent(intent)
    }
}
