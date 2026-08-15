package com.example.electroic

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.electroic.data.remote.RawModuleDataRepository
import com.example.electroic.data.remote.RawModuleFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class RawModuleDataUiState(
    val loading: Boolean = false,
    val sending: Boolean = false,
    val frames: List<RawModuleFrame> = emptyList(),
    val message: String? = null
)

class RawModuleDataViewModel(private val repository: RawModuleDataRepository) : ViewModel() {
    private val _state = MutableStateFlow(RawModuleDataUiState())
    val state = _state.asStateFlow()

    fun refresh(deviceId: String) {
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, message = null)
            repository.load(deviceId).onSuccess { frames ->
                _state.value = _state.value.copy(loading = false, frames = frames)
            }.onFailure { error ->
                _state.value = _state.value.copy(loading = false, message = error.message ?: "原始数据读取失败")
            }
        }
    }

    fun send(deviceId: String, transport: String, payload: String) {
        if (payload.isBlank()) {
            _state.value = _state.value.copy(message = "请输入要下发的原始数据")
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(sending = true, message = null)
            repository.send(deviceId, transport, payload).onSuccess {
                _state.value = _state.value.copy(sending = false, message = "原始数据已提交")
                refresh(deviceId)
            }.onFailure { error ->
                _state.value = _state.value.copy(sending = false, message = error.message ?: "原始数据下发失败")
            }
        }
    }
}

class RawModuleDataViewModelFactory(private val repository: RawModuleDataRepository) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = RawModuleDataViewModel(repository) as T
}
