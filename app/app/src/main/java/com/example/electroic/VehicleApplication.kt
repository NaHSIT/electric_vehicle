/**
 * 模块作用：初始化应用级依赖，并提供蓝牙管理器和远程升级仓库实例。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic

import android.app.Application
import com.baidu.mapapi.SDKInitializer
import com.example.electroic.data.AppPreferences
import com.example.electroic.data.bluetooth.BleManager
import com.example.electroic.data.remote.HttpRemoteVehicleCommandRepository
import com.example.electroic.data.remote.RemoteVehicleCommandRepository
import com.example.electroic.data.remote.HttpVehicleLocationRepository
import com.example.electroic.data.remote.VehicleLocationRepository
import com.example.electroic.data.remote.HardwareStatusRepository
import com.example.electroic.data.remote.HttpHardwareStatusRepository
import com.example.electroic.data.remote.RawModuleDataRepository
import com.example.electroic.data.remote.HttpRawModuleDataRepository

class VehicleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SDKInitializer.setAgreePrivacy(this, true)
        SDKInitializer.initialize(this)
    }
    val preferences: AppPreferences by lazy { AppPreferences(this) }
    val bleManager: BleManager by lazy { BleManager(this) }
    val remoteVehicleCommandRepository: RemoteVehicleCommandRepository by lazy { HttpRemoteVehicleCommandRepository() }
    val vehicleLocationRepository: VehicleLocationRepository by lazy { HttpVehicleLocationRepository() }
    val hardwareStatusRepository: HardwareStatusRepository by lazy { HttpHardwareStatusRepository() }
    val rawModuleDataRepository: RawModuleDataRepository by lazy { HttpRawModuleDataRepository() }
}
