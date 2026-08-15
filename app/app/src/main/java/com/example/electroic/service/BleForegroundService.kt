/**
 * 模块作用：在后台维持车辆 BLE 连接，处理系统回调并发布前台通知。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.electroic.MainActivity
import com.example.electroic.R
import com.example.electroic.VehicleApplication
import com.example.electroic.domain.VehicleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque

class BleForegroundService : Service() {
    companion object { const val CHANNEL_ID = "vehicle_connection"; const val NOTIFICATION_ID = 1001 }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var monitorJob: Job? = null

    override fun onCreate() {
        // 前台服务启动后复用应用级 BLE 管理器，避免后台重复创建连接。
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "车辆连接", NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        startForeground(
            NOTIFICATION_ID,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("爱马士")
                .setContentText("车辆自动连接服务运行中")
                .setContentIntent(openApp)
                .setOngoing(true)
                .build()
        )
        startVehicleMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null

    private fun startVehicleMonitor() {
        // 监听车辆状态流并更新通知，让用户在后台也能看到连接状态。
        if (monitorJob?.isActive == true) return
        val app = application as VehicleApplication
        val ble = app.bleManager
        val preferences = app.preferences
        monitorJob = scope.launch {
            val nearWindow = ArrayDeque<Boolean>()
            var lastUnlockAttemptAt = 0L
            var reconnectAttempt = 0
            val reconnectDelays = longArrayOf(2_000, 3_000, 5_000, 8_000, 15_000, 30_000)
            while (isActive) {
                val stored = preferences.vehicle.first()
                val state = ble.state.value
                val connected = state in setOf(VehicleState.LOCKED, VehicleState.BLE_OWNER, VehicleState.REMOTE_BORROW)
                if (!ble.hasPermissions() || !ble.isBluetoothEnabled()) {
                    reconnectAttempt = 0
                    nearWindow.clear()
                    lastUnlockAttemptAt = 0L
                    delay(1_000)
                    continue
                }
                if (state == VehicleState.CONNECTING) {
                    // 连接超时由蓝牙管理器统一负责，前台服务不能替换正在进行的 GATT 操作。
                    delay(1_000)
                    continue
                }
                if (!connected) {
                    stored.address?.let { address ->
                        delay(reconnectDelays[reconnectAttempt.coerceAtMost(reconnectDelays.lastIndex)])
                        if (ble.isBluetoothEnabled() && ble.state.value != VehicleState.CONNECTING) ble.connect(address)
                        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(reconnectDelays.lastIndex)
                    } ?: delay(5_000)
                    continue
                }
                reconnectAttempt = 0
                ble.refreshRssi()
                delay(2_000)
                val rssi = ble.rssi.value ?: continue
                val currentState = ble.state.value
                val unlocked = currentState == VehicleState.BLE_OWNER || currentState == VehicleState.REMOTE_BORROW

                if (unlocked) {
                    nearWindow.clear()
                    lastUnlockAttemptAt = 0L
                } else if (stored.settings.autoUnlock) {
                    nearWindow.addLast(rssi >= stored.settings.nearThreshold)
                    while (nearWindow.size > 5) nearWindow.removeFirst()
                    val nearHits = nearWindow.count { it }
                    val retryAllowed = System.currentTimeMillis() - lastUnlockAttemptAt >= 10_000L
                    if (nearHits >= 3 && retryAllowed) {
                        if (ble.write("UNLOCK")) {
                            lastUnlockAttemptAt = System.currentTimeMillis()
                            ble.showMessage("已检测到车辆靠近，正在自动解锁")
                            nearWindow.clear()
                        }
                    }
                } else {
                    nearWindow.clear()
                    lastUnlockAttemptAt = 0L
                }

                // 安全策略：App 不根据 RSSI、4G 或连接断开自动发送 LOCK。
                // 只有用户在界面完成二次确认后，才允许主动调用 vm.lock() 发送锁车命令。
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
