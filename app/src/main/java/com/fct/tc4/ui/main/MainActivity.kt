// MainActivity.kt -- This file is part of tiny_container.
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
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fct.tc4.ContainerManager
import com.fct.tc4.ContainerRunState
import com.fct.tc4.ContainerService
import com.fct.tc4.R
import com.fct.tc4.activeCode
import com.fct.tc4.databinding.Tc4ActivityMainBinding
import com.fct.tc4.ui.misc.WipeLayout
import com.fct.tc4.ui.page.ContainerInstallFragment
import com.fct.tc4.ui.page.ContainerMainFragment
import com.fct.tc4.ui.page.ContainerManageFragment
import com.fct.tc4.ui.misc.Global
import com.fct.tc4.ui.page.TerminalFragment
import com.fct.tc4.ui.page.ContainerManageViewModel
import com.google.android.material.snackbar.Snackbar
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private lateinit var binding: Tc4ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()

    /** 通知“停止”动作触发，等待 ContainerMainFragment 弹出退出确认框 */
    private var pendingExitConfirm = false

    /** 是否观察到当前容器曾处于启动/运行状态，用于判断意外结束 */
    private var observedActive = false


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingExitConfirm = savedInstanceState?.getBoolean(KEY_PENDING_EXIT_CONFIRM, false) ?: false
        if (ContainerManager.activeCode == null) {
            pendingExitConfirm = false
        }
        enableEdgeToEdge()
        binding = Tc4ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        ViewCompat.setOnApplyWindowInsetsListener(binding.main) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val navInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            // 软键盘弹出时，将 WipeLayout（终端容器）上推
            // 需减去导航栏/手势横条高度——imeInsets 可能已包含该区域，避免抬得过多
            val keyboardHeight = (imeInsets.bottom - navInsets.bottom).coerceAtLeast(0)
            binding.wiper.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = keyboardHeight
            }
            insets
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.screen.collect { screen ->
                        showFragmentForScreen(screen)
                        invalidateOptionsMenu()
                    }
                }
                launch {
                    viewModel.isTerminalOpen.collect { open ->
                        if (open) {
                            showTerminal()
                        } else {
                            hideTerminal()
                        }
                    }
                }
                launch {
                    ContainerManager.runState.collect { state ->
                        val screen = viewModel.screen.value
                        val active = state.activeCode
                        if (screen is MainViewModel.Screen.ContainerMain) {
                            if (active == screen.code) {
                                observedActive = true
                            } else if (active == null && observedActive) {
                                observedActive = false
                                viewModel.navigateTo(MainViewModel.Screen.ContainerManage)
                            }
                        } else {
                            observedActive = false
                        }
                    }
                }
            }
        }

        if (savedInstanceState == null) {
            resolveIntentAction(intent)
        } else if (viewModel.screen.value is MainViewModel.Screen.Init) {
            resolveIntentAction(intent)
        } else if (intent?.action == ACTION_STOP_CONTAINER_CONFIRM) {
            onStopContainerConfirmLaunch()
        }

        // 拦截返回键：终端打开时走动画退出，不直接弹出后栈
        onBackPressedDispatcher.addCallback(this) {
            if (viewModel.isTerminalOpen.value) {
                viewModel.closeTerminal()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        }
    }

    private fun applyTerminalBlur(fragment: TerminalFragment) {
        val radius = Global.terminalBlurRadius
        val enabled = radius > 0f && Global.terminalBgOpacity < 100
        fragment.getBlurView()?.setupWith(binding.blurTarget)
            ?.setBlurRadius(radius)
            ?.setBlurEnabled(enabled)
    }

    private fun showTerminal() {
        val existing = supportFragmentManager.findFragmentById(R.id.terminal_overlay)
        if (existing != null && existing.view != null) {
            binding.root.post {
                (existing as? TerminalFragment)?.let { applyTerminalBlur(it) }
            }
            return
        }
        val fragment = TerminalFragment()
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            addToBackStack("terminal")
            replace(R.id.terminal_overlay, fragment, "Terminal")
        }
        binding.root.post {
            val addedFragment = supportFragmentManager.findFragmentByTag("Terminal") as? TerminalFragment
            addedFragment?.let {
                applyTerminalBlur(it)
                binding.wiper.startWipeAnimation(
                    isIn = true,
                    direction = WipeLayout.Direction.TOP_TO_BOTTOM,
                    durationMs = 300
                )
            }
        }
    }

    private fun hideTerminal() {
        val fragment = supportFragmentManager.findFragmentByTag("Terminal")
        if (fragment != null) {
            binding.wiper.startWipeAnimation(
                isIn = false,
                direction = WipeLayout.Direction.BOTTOM_TO_TOP,
                durationMs = 300
            ) {
                supportFragmentManager.popBackStack()
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.terminalToggle -> {
                viewModel.toggleTerminal()
                true
            }
            R.id.containerImport -> {
                val fragment = supportFragmentManager.findFragmentByTag("ContainerManage") as? ContainerManageFragment
                fragment?.onImportAction()
                true
            }
            R.id.enterGui -> {
                val fragment = supportFragmentManager.findFragmentByTag("ContainerMain") as? ContainerMainFragment
                fragment?.onEnterGui()
                true
            }
            R.id.file -> {
                val fragment = supportFragmentManager.findFragmentByTag("ContainerInstall") as? ContainerInstallFragment
                fragment?.onFileAccessAction()
                true
            }
            R.id.battery -> {
                val fragment = supportFragmentManager.findFragmentByTag("ContainerInstall") as? ContainerInstallFragment
                fragment?.onBatteryAction()
                true
            }
            R.id.notification -> {
                val fragment = supportFragmentManager.findFragmentByTag("ContainerInstall") as? ContainerInstallFragment
                fragment?.onNotificationAction()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resolveIntentAction(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PENDING_EXIT_CONFIRM, pendingExitConfirm)
    }

    /** ContainerMainFragment 消费通知停止动作带来的退出确认请求 */
    fun consumePendingExitConfirm(): Boolean {
        val result = pendingExitConfirm
        pendingExitConfirm = false
        return result
    }

    private fun showFragmentForScreen(screen: MainViewModel.Screen) {
        val fragment: Fragment
        val tag: String
        when (screen) {
            is MainViewModel.Screen.Init -> return
            is MainViewModel.Screen.ContainerManage -> {
                fragment = ContainerManageFragment()
                tag = "ContainerManage"
            }
            is MainViewModel.Screen.ContainerInstall -> {
                fragment = ContainerInstallFragment().apply {
                    arguments = Bundle().apply {
                        putString("code", screen.code)
                        putString("webpage", screen.webpage)
                    }
                }
                tag = "ContainerInstall"
            }
            is MainViewModel.Screen.ContainerMain -> {
                val active = ContainerManager.activeCode
                if (active != null && active != screen.code) {
                    viewModel.navigateTo(MainViewModel.Screen.ContainerManage)
                    return
                }
                if (active == null) {
                    ContainerService.start(applicationContext, screen.code)
                } else if (ContainerManager.runState.value is ContainerRunState.Running) {
                    observedActive = true
                }
                fragment = ContainerMainFragment().apply {
                    arguments = Bundle().apply {
                        putString("code", screen.code)
                    }
                }
                tag = "ContainerMain"
            }
        }
        if (supportFragmentManager.findFragmentByTag(tag) != null) return
        supportFragmentManager.commit {
            replace(R.id.fragment_container, fragment, tag)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.clear()
        return when (viewModel.screen.value) {
            is MainViewModel.Screen.ContainerManage -> {
                menuInflater.inflate(R.menu.tc4_fragment_container_manage, menu)
                true
            }
            is MainViewModel.Screen.ContainerMain -> {
                menuInflater.inflate(R.menu.tc4_fragment_container_main, menu)
                true
            }
            is MainViewModel.Screen.ContainerInstall -> {
                menuInflater.inflate(R.menu.tc4_fragment_container_install, menu)
                true
            }
            else -> {
                // Init 无菜单
                false
            }
        }
    }

    // ─── Intent 解析 ──────────────────────────────────────────

    private fun resolveIntentAction(intent: Intent?) {
        when (intent?.action) {
            ACTION_STOP_CONTAINER_CONFIRM -> onStopContainerConfirmLaunch()
            Intent.ACTION_MAIN -> onNormalLaunch()
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> onImportFile(intent)
            ACTION_SHORTCUT -> onShortcutLaunch(intent)
            else -> onNormalLaunch()
        }
    }

    private fun onStopContainerConfirmLaunch() {
        // 清除 action，避免 Activity 旋转重建时重复触发
        intent?.let { it.action = null }
        val code = ContainerManager.activeCode
        if (code == null) {
            if (viewModel.screen.value is MainViewModel.Screen.Init) {
                onNormalLaunch()
            }
            return
        }
        val screen = viewModel.screen.value
        when (screen) {
            is MainViewModel.Screen.Init,
            is MainViewModel.Screen.ContainerManage -> {
                pendingExitConfirm = true
                viewModel.navigateTo(MainViewModel.Screen.ContainerMain(code))
            }
            is MainViewModel.Screen.ContainerMain -> {
                if (screen.code == code) {
                    val fragment = supportFragmentManager.findFragmentByTag("ContainerMain") as? ContainerMainFragment
                    if (fragment?.view != null) {
                        fragment.showExitConfirmDialog()
                    } else {
                        pendingExitConfirm = true
                    }
                } else {
                    pendingExitConfirm = true
                    viewModel.navigateTo(MainViewModel.Screen.ContainerMain(code))
                }
            }
            is MainViewModel.Screen.ContainerInstall -> {
                // 安装过程中不打断当前流程
            }
        }
    }

    private fun onNormalLaunch() {
        // 已完成初始导航，不再重复导航（singleTask 下 onNewIntent 可能再次触发 ACTION_MAIN）
        if (viewModel.screen.value !is MainViewModel.Screen.Init) {
            val current = viewModel.screen.value
            val active = ContainerManager.activeCode
            if (current is MainViewModel.Screen.ContainerManage && active != null) {
                viewModel.navigateTo(MainViewModel.Screen.ContainerMain(active))
            }
            return
        }

        val activeCode = ContainerManager.activeCode
        if (activeCode != null) {
            viewModel.navigateTo(MainViewModel.Screen.ContainerMain(activeCode))
            return
        }

        if (!Global.isFirstLaunchDone && Global.hasBuiltInRootfs() && Global.installedContainers.isEmpty()) {
            val containerViewModel: ContainerManageViewModel by viewModels()
            containerViewModel.autoInstallBuiltInContainer()
            viewModel.navigateTo(MainViewModel.Screen.ContainerManage)
            return
        }

        val autoCode = Global.autoLaunch
        if (autoCode.isNotEmpty() && autoCode in Global.installedContainers) {
            viewModel.navigateTo(MainViewModel.Screen.ContainerMain(autoCode))
        } else {
            if (autoCode.isNotEmpty()) {
                Global.autoLaunch = ""
            }
            viewModel.navigateTo(MainViewModel.Screen.ContainerManage)
        }
    }

    private fun onImportFile(intent: Intent) {
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            }
        }

        if (uris.isEmpty()) {
            if (viewModel.screen.value is MainViewModel.Screen.Init) {
                onNormalLaunch()
            }
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val app = application
            val publicDir = File(app.filesDir, "public")
            publicDir.mkdirs()

            var copiedCount = 0
            uris.forEach { uri ->
                try {
                    val fileName = getFileName(uri) ?: "file_${System.currentTimeMillis()}"
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        File(publicDir, fileName).outputStream().use { output ->
                            input.copyTo(output, bufferSize = 8192)
                        }
                    }
                    copiedCount++
                } catch (_: Exception) { }
            }

            withContext(Dispatchers.Main) {
                Snackbar.make(binding.root,
                    getString(R.string.tc4_import_file_result, copiedCount, uris.size),
                    Snackbar.LENGTH_SHORT).show()
            }

            if (viewModel.screen.value is MainViewModel.Screen.Init) {
                withContext(Dispatchers.Main) {
                    onNormalLaunch()
                }
            }
        }
    }

    private fun getFileName(uri: Uri): String? {
        var name: String? = null
        if (uri.scheme == "content") {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = cursor.getString(idx)
                }
            }
        }
        if (name == null) name = uri.lastPathSegment
        return name?.substringAfterLast('/')?.substringAfterLast('\\')
    }

    private fun onShortcutLaunch(intent: Intent) {
        val code = intent.getStringExtra("shortcut_code") ?: return
        val command = intent.getStringExtra("shortcut_command") ?: return

        // 检查容器是否存在
        if (code !in Global.installedContainers) {
            Snackbar.make(binding.root, getString(R.string.tc4_shortcut_container_not_found, code), Snackbar.LENGTH_LONG).show()
            if (viewModel.screen.value is MainViewModel.Screen.Init) {
                onNormalLaunch()
            }
            return
        }

        val screen = viewModel.screen.value
        val active = ContainerManager.activeCode
        val running = ContainerManager.runState.value as? ContainerRunState.Running
        if (active != null && active != code) {
            Snackbar.make(binding.root, R.string.tc4_shortcut_another_running, Snackbar.LENGTH_SHORT).show()
            if (screen is MainViewModel.Screen.Init) {
                onNormalLaunch()
            }
            return
        }

        when (screen) {
            is MainViewModel.Screen.Init,
            is MainViewModel.Screen.ContainerManage -> {
                if (running?.code == code) {
                    // 容器已在运行，只是任务被移除后重新拉起：直接发送命令并进入图形界面
                    Global.sendCommand(command)
                    viewModel.navigateTo(MainViewModel.Screen.ContainerMain(code))
                    lifecycleScope.launch {
                        delay(100)
                        (supportFragmentManager.findFragmentByTag("ContainerMain") as? ContainerMainFragment)?.onEnterGui()
                    }
                } else {
                    MainViewModel.pendingCommandCode = code
                    MainViewModel.pendingCommandText = command
                    viewModel.navigateTo(MainViewModel.Screen.ContainerMain(code))
                }
            }
            is MainViewModel.Screen.ContainerMain -> {
                if (screen.code == code) {
                    if (running?.code == code) {
                        Global.sendCommand(command)
                        lifecycleScope.launch {
                            delay(32)
                            (supportFragmentManager.findFragmentByTag("ContainerMain") as? ContainerMainFragment)?.onEnterGui()
                        }
                    } else {
                        // 容器仍在启动中：暂存命令，待进入 Running 后由 ContainerMainViewModel 发送
                        MainViewModel.pendingCommandCode = code
                        MainViewModel.pendingCommandText = command
                    }
                } else {
                    Snackbar.make(binding.root, R.string.tc4_shortcut_another_running, Snackbar.LENGTH_SHORT).show()
                }
            }
            else -> {}
        }
    }

    companion object {
        const val ACTION_SHORTCUT = "com.fct.tc4.action.SHORTCUT"
        const val ACTION_STOP_CONTAINER_CONFIRM = "com.fct.tc4.action.STOP_CONTAINER_CONFIRM"
        private const val KEY_PENDING_EXIT_CONFIRM = "pending_exit_confirm"
    }
}
