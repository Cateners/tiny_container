// ContainerMainViewModel.kt -- This file is part of tiny_container.
//
// Copyright (C) 2026 Caten Hu
//
// Tiny Container is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published
// by the Free Software Foundation, either version 3 of the License,
// or any later version.
//
// Tiny Container is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty
// of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
// See the GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see http://www.gnu.org/licenses/.

package com.fct.tc4.ui.page

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fct.tc4.ContainerManager
import com.fct.tc4.ContainerRunState
import com.fct.tc4.GuiNavigationEvent
import com.fct.tc4.R
import com.fct.tc4.activeCode
import com.fct.tc4.ui.main.MainViewModel
import com.fct.tc4.ui.misc.ConfigManager
import com.fct.tc4.ui.misc.Global
import com.fct.tc4.ui.misc.UpdateChecker
import com.fct.tc4.ui.misc.UpdateResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ContainerMainViewModel(
    application: Application,
    private val code: String
) : AndroidViewModel(application) {

    private var config: Map<String, Any>? = null

    private val _configState = MutableStateFlow<Map<String, Any>?>(null)
    val configState: StateFlow<Map<String, Any>?> = _configState.asStateFlow()

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** 管理器发出的图形界面导航事件（不重放，Activity 不可见时自然丢弃） */
    val navigationEvents: SharedFlow<GuiNavigationEvent> = ContainerManager.navigationEvents

    private val _updateEvent = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val updateEvent: SharedFlow<String> = _updateEvent.asSharedFlow()

    /** 是否曾观察到本容器处于启动/运行状态 */
    private var attachedActive = false
    private var pendingCommandJob: Job? = null

    init {
        viewModelScope.launch {
            val loaded = ConfigManager.load(code)
            if (loaded == null) {
                _errorMessage.value = getApplication<Application>()
                    .getString(R.string.tc4_container_config_lost, code)
                _isInitialized.value = true
                return@launch
            }
            if (loaded["boot_command"] !is String) {
                _errorMessage.value = getApplication<Application>()
                    .getString(R.string.tc4_container_missing_boot_cmd, code)
                _isInitialized.value = true
                return@launch
            }
            config = loaded
            _configState.value = loaded

            // 自动检测更新
            if (Global.autoCheckUpdate) {
                viewModelScope.launch(Dispatchers.IO) {
                    when (val result = UpdateChecker.check(getApplication())) {
                        is UpdateResult.NewVersion -> _updateEvent.tryEmit(result.version)
                        else -> {}
                    }
                }
            }
        }

        // 观察管理器状态：附着到运行中的容器或等待启动完成
        viewModelScope.launch {
            ContainerManager.runState.collect { state ->
                val stateCode = state.activeCode
                if (stateCode == code) {
                    attachedActive = true
                    when (state) {
                        is ContainerRunState.Running -> {
                            _isInitialized.value = true
                            sendPendingCommandIfNeeded()
                        }
                        is ContainerRunState.Starting -> {
                            _isInitialized.value = false
                        }
                        ContainerRunState.Idle -> {}
                    }
                } else if (stateCode == null && attachedActive) {
                    attachedActive = false
                    _isInitialized.value = false
                }
            }
        }
    }

    private fun sendPendingCommandIfNeeded() {
        if (MainViewModel.pendingCommandCode != code) return
        val cmd = MainViewModel.pendingCommandText
        MainViewModel.clearPendingCommand()
        if (cmd.isNullOrEmpty()) return
        pendingCommandJob?.cancel()
        pendingCommandJob = viewModelScope.launch {
            delay(2000)
            val current = ContainerManager.runState.value
            if (current is ContainerRunState.Running && current.code == code) {
                Global.sendCommand(cmd)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun enterGui() {
        val cfg = config ?: return
        viewModelScope.launch {
            val features = cfg["feature"] as? List<Map<String, Any>> ?: emptyList()
            for (feature in features) {
                val type = feature["type"] as? String ?: continue
                if (feature["enabled"] as? Boolean != true) continue
                when (type) {
                    "webview" -> {
                        val link = feature["link"] as? String ?: return@launch
                        ContainerManager.emitGuiNavigation(GuiNavigationEvent.OpenWebView(link))
                    }
                    "avnc" -> {
                        val link = feature["link"] as? String ?: return@launch
                        val adaptToScreenSize = feature["adapt_to_screen_size"] as? Boolean ?: return@launch
                        val scaleRatio = (feature["scale_ratio"] as? Number)?.toDouble() ?: return@launch
                        val useUnixSocket = feature["use_unix_socket"] as? Boolean ?: true
                        ContainerManager.emitGuiNavigation(
                            GuiNavigationEvent.OpenAvnc(link, adaptToScreenSize, scaleRatio, useUnixSocket)
                        )
                    }
                    "x11" -> {
                        ContainerManager.emitGuiNavigation(GuiNavigationEvent.OpenX11)
                    }
                }
            }
        }
    }

    fun exitContainer() {
        ContainerManager.stop()
    }

    fun saveConfig() {
        config?.let { ConfigManager.save(code, it) }
    }

    class Factory(private val application: Application, private val code: String) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ContainerMainViewModel(application, code) as T
        }
    }
}
