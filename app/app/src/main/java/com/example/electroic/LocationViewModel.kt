package com.example.electroic

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.electroic.domain.LocationUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LocationViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = (application.applicationContext as VehicleApplication).vehicleLocationRepository
    private val _uiState = MutableStateFlow(LocationUiState())
    val uiState: StateFlow<LocationUiState> = _uiState.asStateFlow()

    fun refresh(deviceId: String?) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(loading = true, error = null)
            withContext(Dispatchers.IO) { repository.load(deviceId) }
                .onSuccess { (summary, track) ->
                    val previous = _uiState.value
                    val freshPoint = summary.location
                    val retainedPoint = freshPoint ?: previous.summary.location
                    val samePoint = freshPoint != null && previous.summary.location?.timestamp == freshPoint.timestamp
                    val stale = retainedPoint != null && (freshPoint == null || samePoint || !summary.connected)
                    val merged = summary.copy(
                        location = retainedPoint,
                        lastSeen = summary.lastSeen ?: previous.summary.lastSeen,
                        locationStale = stale
                    )
                    _uiState.value = LocationUiState(
                        loading = false,
                        summary = merged,
                        track = if (track.isNotEmpty()) track else previous.track,
                        error = if (stale) "当前没有新的 GPS/4G 定位，显示最后一次有效位置" else null
                    )
                }
                .onFailure {
                    // 网络暂时失败时也不清空最后一次有效坐标；仅提示数据不是实时的。
                    val previous = _uiState.value
                    _uiState.value = previous.copy(
                        loading = false,
                        error = if (previous.summary.location != null) {
                            "暂时无法连接服务器，显示最后一次有效位置"
                        } else {
                            it.message ?: "读取定位失败"
                        },
                        summary = previous.summary.copy(locationStale = previous.summary.location != null)
                    )
                }
        }
    }

    /** 仅清除地图当前显示的轨迹，不删除服务器历史数据。 */
    fun clearDisplayedTrack() {
        _uiState.value = _uiState.value.copy(track = emptyList())
    }
}
