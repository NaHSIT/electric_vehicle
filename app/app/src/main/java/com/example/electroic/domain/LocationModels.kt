package com.example.electroic.domain

data class GeoPoint(
    val longitude: Double,
    val latitude: Double,
    val timestamp: String = ""
)

data class VehicleLocationSummary(
    val deviceId: String? = null,
    val location: GeoPoint? = null,
    val totalMileageM: Double = 0.0,
    val connected: Boolean = false,
    val lastSeen: String? = null,
    /** 当前坐标是否来自最近一次有效上报，而不是本次刷新获得的新坐标。 */
    val locationStale: Boolean = false
)

data class LocationUiState(
    val loading: Boolean = false,
    val summary: VehicleLocationSummary = VehicleLocationSummary(),
    val track: List<GeoPoint> = emptyList(),
    val error: String? = null
)

data class HardwareStatus(
    val connected: Boolean = false,
    val lastSeen: String? = null,
    val firmwareVersion: String? = null,
    val mode: String = "--",
    val ble: Boolean = false,
    val air: Boolean = false,
    val moduleReady: Boolean = false,
    val power: Boolean = false,
    val smallBuzzer: Boolean = false,
    val largeRelay: Boolean = false,
    val find: Boolean = false,
    val ota: Boolean = false,
    val updatedAt: String? = null
)
