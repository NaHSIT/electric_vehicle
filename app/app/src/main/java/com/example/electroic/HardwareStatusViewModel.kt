package com.example.electroic

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.electroic.domain.HardwareStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HardwareStatusViewModel(private val repository: com.example.electroic.data.remote.HardwareStatusRepository) : ViewModel() {
    private val _state = MutableStateFlow(HardwareStatus())
    val state = _state.asStateFlow()
    fun refresh(deviceId: String?) { viewModelScope.launch { withContext(Dispatchers.IO) { repository.load(deviceId) }.onSuccess { _state.value = it } } }
}

class HardwareStatusViewModelFactory(private val repository: com.example.electroic.data.remote.HardwareStatusRepository) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = HardwareStatusViewModel(repository) as T
}
