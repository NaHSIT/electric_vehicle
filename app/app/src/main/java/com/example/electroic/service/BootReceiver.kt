/**
 * 模块作用：接收设备启动广播，在系统启动后恢复车辆 BLE 后台服务。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.example.electroic.VehicleApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as VehicleApplication
                val stored = app.preferences.vehicle.first()
                if (stored.address != null && app.bleManager.hasPermissions()) {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, BleForegroundService::class.java)
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
