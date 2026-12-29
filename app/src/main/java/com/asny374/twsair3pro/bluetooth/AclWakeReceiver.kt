package com.asny374.twsair3pro.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * 进程被杀后的静态蓝牙唤醒接收器（支持 ACL_CONNECTED / A2DP / HFP 已连接事件）：
 * - 与 GaiaClient 动态接收器互斥：若进程已存活（GaiaClient.peek() != null），立即返回交由动态接收器秒级处理，杜绝双份重复响应；
 * - 严格按 targetMac + lastMac 与已配对状态过滤，连接其他任何蓝牙设备不初始化客户端、不拉起服务；
 * - 尊重保活开关：用户关闭保活时不自动后台唤醒。
 */
class AclWakeReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isAcl = action == BluetoothDevice.ACTION_ACL_CONNECTED
        val isProfileConnected = (action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED ||
            action == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED) &&
            intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED) ==
            BluetoothProfile.STATE_CONNECTED
        if (!isAcl && !isProfileConnected) return

        // 进程存活时由 GaiaClient 单一动态接收器直接处理，避免重复接收与静态广播延迟
        if (GaiaClient.peek() != null) return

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
        if (!prefs.getBoolean("fgService", true)) return

        val targetMac = prefs.getString("targetMac", "").orEmpty()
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

        GaiaClient.get(context).handleAclIntent(intent)
    }
}
