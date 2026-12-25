// MainViewModel.kt -- This file is part of tiny_container.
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

package com.fct.tc4.ui.main

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.fct.tc4.ContainerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MainViewModel(
    application: Application,
    private val savedStateHandle: SavedStateHandle
) : AndroidViewModel(application) {

    private val _screen = MutableStateFlow<Screen>(restoreScreen())
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    fun navigateTo(target: Screen) {
        viewModelScope.launch {
            persistScreen(target)
            _screen.value = target
        }
    }

    private fun persistScreen(target: Screen) {
        when (target) {
            Screen.Init -> {
                savedStateHandle[KEY_TYPE] = TYPE_INIT
            }
            Screen.ContainerManage -> {
                savedStateHandle[KEY_TYPE] = TYPE_MANAGE
                savedStateHandle.remove<String>(KEY_CODE)
                savedStateHandle.remove<String>(KEY_WEBPAGE)
            }
            is Screen.ContainerInstall -> {
                savedStateHandle[KEY_TYPE] = TYPE_INSTALL
                savedStateHandle[KEY_CODE] = target.code
                savedStateHandle[KEY_WEBPAGE] = target.webpage
            }
            is Screen.ContainerMain -> {
                savedStateHandle[KEY_TYPE] = TYPE_MAIN
                savedStateHandle[KEY_CODE] = target.code
                savedStateHandle.remove<String>(KEY_WEBPAGE)
            }
        }
    }

    private fun restoreScreen(): Screen {
        val type = savedStateHandle.get<String>(KEY_TYPE)
        val activeCode = ContainerManager.activeCode
        return when (type) {
            TYPE_INSTALL -> Screen.ContainerInstall(
                code = savedStateHandle.get<String>(KEY_CODE) ?: "",
                webpage = savedStateHandle.get<String>(KEY_WEBPAGE)
            )
            TYPE_MAIN -> {
                val code = savedStateHandle.get<String>(KEY_CODE) ?: ""
                if (code.isNotEmpty() && activeCode == code) {
                    Screen.ContainerMain(code)
                } else if (activeCode != null) {
                    Screen.ContainerMain(activeCode)
                } else {
                    Screen.ContainerManage
                }
            }
            TYPE_MANAGE -> {
                if (activeCode != null) Screen.ContainerMain(activeCode)
                else Screen.ContainerManage
            }
            TYPE_INIT -> Screen.Init
            else -> Screen.Init
        }
    }

    sealed class Screen {
        data object Init : Screen()
        data object ContainerManage : Screen()
        data class ContainerInstall(val code: String, val webpage: String?) : Screen()
        data class ContainerMain(val code: String) : Screen()
    }


    private val _isTerminalOpen = MutableStateFlow(false)
    val isTerminalOpen: StateFlow<Boolean> = _isTerminalOpen.asStateFlow()

    fun toggleTerminal() {
        _isTerminalOpen.value = !_isTerminalOpen.value
    }

    fun closeTerminal() {
        _isTerminalOpen.value = false
    }

    // ================ 待执行的捷径命令（内存临时态） ================

    companion object {
        private const val KEY_TYPE = "screen_type"
        private const val KEY_CODE = "screen_code"
        private const val KEY_WEBPAGE = "screen_webpage"

        private const val TYPE_INIT = "init"
        private const val TYPE_MANAGE = "manage"
        private const val TYPE_INSTALL = "install"
        private const val TYPE_MAIN = "main"

        /**
         * 桌面捷径启动时，如果容器未运行，先暂存命令，
         * 等容器进入 Running 状态后发送。
         */
        @Volatile
        var pendingCommandCode: String? = null

        @Volatile
        var pendingCommandText: String? = null

        fun clearPendingCommand() {
            pendingCommandCode = null
            pendingCommandText = null
        }
    }
}
