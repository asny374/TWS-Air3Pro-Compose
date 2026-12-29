package com.asny374.twsair3pro.bluetooth

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * 进程被杀后监听目标耳机的 ACL 连接广播以唤醒重连（条目 3、4）。
 * 严格前置过滤：仅当广播设备 MAC 与已记录的目标耳机匹配、未手动断开且具备蓝牙权限时才转发给 GaiaClient，
 * 连接其他任何蓝牙设备时立即返回，绝不拉起前台服务或初始化连接状态机。
 */
class AclWakeReceiver : BroadcastReceiver() {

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
        val lastMac = prefs.getString("lastMac", "").orEmpty()
        if (!GaiaClient.shouldHandleAclDevice(targetMac = "", lastMac = lastMac, incomingMac = dev.address)) {
            return
        }
        GaiaClient.get(context).handleAclIntent(intent)
    }
}
