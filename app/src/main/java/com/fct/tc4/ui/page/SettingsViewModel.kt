// SettingsViewModel.kt -- This file is part of tiny_container.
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
import android.os.Build
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.fct.tc4.ContainerManager
import com.fct.tc4.R
import com.fct.tc4.ui.misc.Global
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// ===================== Data Models =====================

sealed class SettingsItem {
    abstract val id: String

    @get:StringRes
    abstract val titleRes: Int

    @get:StringRes
    abstract val descriptionRes: Int
}

/** 开关型设置项 */
data class SwitchSetting(
    override val id: String,
    @StringRes override val titleRes: Int,
    @StringRes override val descriptionRes: Int,
    val isChecked: Boolean
) : SettingsItem()

/** 动作型设置项（点击执行跳转/请求，无开关） */
data class ActionSetting(
    override val id: String,
    @StringRes override val titleRes: Int,
    @StringRes override val descriptionRes: Int
) : SettingsItem()

/** 滑条型设置项（当前值不保存在列表中，绑定时从 Global 读取） */
data class SliderSetting(
    override val id: String,
    @StringRes override val titleRes: Int,
    @StringRes override val descriptionRes: Int,
    val min: Int = 0,
    val max: Int = 100,
    val step: Int = 1
) : SettingsItem()

// ===================== ViewModel =====================

class SettingsViewModel(
    application: Application,
    private val code: String
) : AndroidViewModel(application) {

    private val _items = MutableStateFlow<List<SettingsItem>>(emptyList())
    val items: StateFlow<List<SettingsItem>> = _items.asStateFlow()

    init { refresh() }

    /** 切换开关状态并持久化 */
    fun toggle(item: SwitchSetting) {
        val newChecked = !item.isChecked
        when (item.id) {
            "auto_launch" -> Global.autoLaunch = if (newChecked) code else ""
            "auto_launch_gui" -> Global.autoLaunchGui = newChecked
            "reset_bootstrap" -> Global.shouldResetBootstrap = newChecked
            "use_legacy_proot" -> Global.useLegacyProot = newChecked
            "auto_check_update" -> Global.autoCheckUpdate = newChecked
            "keep_awake" -> {
                Global.keepAwake = newChecked
                ContainerManager.onKeepAwakeSettingChanged()
            }
        }
        refresh()
    }

    /** 读取滑条当前值（以 Global 为唯一数据源） */
    fun sliderValue(item: SliderSetting): Int {
        val value = when (item.id) {
            "terminal_bg_opacity" -> Global.terminalBgOpacity
            "terminal_blur_percent" -> Global.terminalBlurPercent
            else -> item.min
        }
        return value.coerceIn(item.min, item.max)
    }

    /** 更新滑条设置并持久化（不重建列表，避免拖动时闪烁） */
    fun setSliderValue(item: SliderSetting, value: Int) {
        val clamped = value.coerceIn(item.min, item.max)
        when (item.id) {
            "terminal_bg_opacity" -> Global.terminalBgOpacity = clamped
            "terminal_blur_percent" -> Global.terminalBlurPercent = clamped
        }
    }

    fun refresh() {
        val items = mutableListOf<SettingsItem>(
            ActionSetting(
                id = "launcher_shortcut",
                titleRes = R.string.tc4_settings_shortcut_title,
                descriptionRes = R.string.tc4_settings_shortcut_desc
            ),
            SwitchSetting(
                id = "auto_launch",
                titleRes = R.string.tc4_settings_auto_launch_title,
                descriptionRes = R.string.tc4_settings_auto_launch_desc,
                isChecked = code == Global.autoLaunch
            ),
            SwitchSetting(
                id = "auto_launch_gui",
                titleRes = R.string.tc4_settings_auto_launch_gui_title,
                descriptionRes = R.string.tc4_settings_auto_launch_desc,
                isChecked = Global.autoLaunchGui
            ),
            SwitchSetting(
                id = "use_legacy_proot",
                titleRes = R.string.tc4_settings_legacy_proot_title,
                descriptionRes = R.string.tc4_settings_legacy_proot_desc,
                isChecked = Global.useLegacyProot
            ),
            SwitchSetting(
                id = "keep_awake",
                titleRes = R.string.tc4_settings_keep_awake_title,
                descriptionRes = R.string.tc4_settings_keep_awake_desc,
                isChecked = Global.keepAwake
            ),
            SwitchSetting(
                id = "reset_bootstrap",
                titleRes = R.string.tc4_settings_reset_bootstrap_title,
                descriptionRes = R.string.tc4_settings_reset_bootstrap_desc,
                isChecked = Global.shouldResetBootstrap
            ),
            SwitchSetting(
                id = "auto_check_update",
                titleRes = R.string.tc4_settings_auto_check_update_title,
                descriptionRes = R.string.tc4_settings_auto_check_update_desc,
                isChecked = Global.autoCheckUpdate
            )
        )
        if (Build.VERSION.SDK_INT >= 37) {
            items.add(
                ActionSetting(
                    id = "local_network_permission",
                    titleRes = R.string.tc4_settings_local_network_permission_title,
                    descriptionRes = R.string.tc4_settings_local_network_permission_desc
                )
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            items.add(
                ActionSetting(
                    id = "notification_permission",
                    titleRes = R.string.tc4_settings_notification_permission_title,
                    descriptionRes = R.string.tc4_settings_notification_permission_desc
                )
            )
        }
        items.add(
            ActionSetting(
                id = "manage_files",
                titleRes = R.string.tc4_settings_manage_files_title,
                descriptionRes = R.string.tc4_settings_manage_files_desc
            )
        )
        items.add(
            ActionSetting(
                id = "battery_unlimited",
                titleRes = R.string.tc4_settings_battery_title,
                descriptionRes = R.string.tc4_settings_battery_desc
            )
        )
        items.add(
            SliderSetting(
                id = "terminal_bg_opacity",
                titleRes = R.string.tc4_settings_terminal_opacity_title,
                descriptionRes = R.string.tc4_settings_terminal_opacity_desc
            )
        )
        items.add(
            SliderSetting(
                id = "terminal_blur_percent",
                titleRes = R.string.tc4_settings_terminal_blur_title,
                descriptionRes = R.string.tc4_settings_terminal_blur_desc
            )
        )
        _items.value = items
    }

    class Factory(
        private val application: Application,
        private val code: String
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SettingsViewModel(application, code) as T
        }
    }
}
