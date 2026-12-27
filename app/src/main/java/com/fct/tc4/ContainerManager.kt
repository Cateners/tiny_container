// ContainerManager.kt -- This file is part of tiny_container.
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

package com.fct.tc4

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.fct.tc4.ui.misc.ConfigManager
import com.fct.tc4.ui.misc.Global
import com.fct.tc4.ui.page.Signal9Activity
import com.offsec.nhterm.backend.TerminalSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.io.File
import java.net.BindException
import java.net.DatagramSocket
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

sealed interface ContainerRunState {
    data object Idle : ContainerRunState
    data class Starting(val code: String, val name: String) : ContainerRunState
    data class Running(val code: String, val name: String) : ContainerRunState
}

val ContainerRunState.activeCode: String?
    get() = when (this) {
        ContainerRunState.Idle -> null
        is ContainerRunState.Starting -> code
        is ContainerRunState.Running -> code
    }

sealed interface GuiNavigationEvent {
    data class OpenWebView(val link: String) : GuiNavigationEvent
    data class OpenAvnc(
        val link: String,
        val adaptToScreenSize: Boolean,
        val scaleRatio: Double,
        val useUnixSocket: Boolean
    ) : GuiNavigationEvent
    data object OpenX11 : GuiNavigationEvent
}

/**
 * 进程级容器生命周期管理器。
 *
 * 容器会话、启动流程、feature 服务、X server 和唤醒锁都归这里管理，
 * 不随 Activity/Fragment/ViewModel 的销毁而停止。
 */
object ContainerManager {
    private const val TAG = "ContainerManager"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _runState = MutableStateFlow<ContainerRunState>(ContainerRunState.Idle)
    val runState: StateFlow<ContainerRunState> = _runState.asStateFlow()

    private val _navigationEvents = MutableSharedFlow<GuiNavigationEvent>(extraBufferCapacity = 64)
    val navigationEvents: SharedFlow<GuiNavigationEvent> = _navigationEvents.asSharedFlow()

    private val _micEnabled = MutableStateFlow(false)
    val micEnabled: StateFlow<Boolean> = _micEnabled.asStateFlow()

    val activeCode: String?
        get() = _runState.value.activeCode

    @Volatile
    private var startedActivityCount = 0

    private var startJob: Job? = null
    private var currentConfig: Map<String, Any>? = null
    private var activeSession: TerminalSession? = null
    private var xserverProcess: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null

    val isAppVisible: Boolean
        get() = startedActivityCount > 0

    fun onActivityStarted() {
        startedActivityCount++
    }

    fun onActivityStopped() {
        if (startedActivityCount > 0) startedActivityCount--
    }

    fun emitGuiNavigation(event: GuiNavigationEvent) {
        _navigationEvents.tryEmit(event)
    }

    fun isActiveFor(code: String): Boolean = activeCode == code

    /**
     * 启动容器；已有同 code 容器启动/运行时复用；已有其他容器运行时拒绝。
     * 返回是否已接受（或已处于该容器的启动/运行状态）。
     */
    fun start(code: String): Boolean {
        when (val state = _runState.value) {
            is ContainerRunState.Starting -> return state.code == code
            is ContainerRunState.Running -> return state.code == code
            ContainerRunState.Idle -> {}
        }

        val config = ConfigManager.load(code) ?: return false
        if (config["boot_command"] !is String) return false
        val name = (config["name"] as? String)?.ifBlank { null } ?: code
        currentConfig = config
        _runState.value = ContainerRunState.Starting(code, name)
        updateWakeLock()

        startJob = scope.launch {
            try {
                setupSession(code)
                withContext(Dispatchers.IO) {
                    launchContainer(code, config)
                }
                val cur = _runState.value
                if (cur is ContainerRunState.Starting && cur.code == code && activeSession != null) {
                    _runState.value = ContainerRunState.Running(code, name)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start container $code", e)
                val session = activeSession
                activeSession = null
                startJob = null
                stopFeatureServices()
                killXServer()
                releaseWakeLock()
                currentConfig = null
                if (session != null) {
                    val pid = session.pid
                    if (pid > 0) {
                        try {
                            Os.kill(-pid, OsConstants.SIGQUIT)
                        } catch (_: Exception) {}
                    }
                }
                if (_runState.value.activeCode == code) {
                    _runState.value = ContainerRunState.Idle
                }
            }
        }
        return true
    }

    /** 主动停止当前容器（退出确认、返回管理页等）。 */
    fun stop() {
        if (_runState.value.activeCode == null) return

        val session = activeSession
        activeSession = null
        startJob?.cancel()
        startJob = null

        val config = currentConfig
        val code = _runState.value.activeCode
        val merged = config?.let { collectEnabledOptions(it) }

        stopFeatureServices()
        killXServer()

        val pid = session?.pid ?: Global.terminalSession?.pid ?: 0
        if (pid > 0) {
            try {
                Os.kill(-pid, OsConstants.SIGQUIT)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to kill container process group", e)
            }
        }
        //session?.finishIfRunning()

        Global.newSession()
        Global.setupEnvironment()
        if (code != null) {
            File(Global.appContext.filesDir, "boot_$code.sh").delete()
            merged?.postEndHostCommands?.forEach { Global.sendCommand(it) }
        }

        releaseWakeLock()
        currentConfig = null
        _runState.value = ContainerRunState.Idle
    }

    fun startMicrophone() {
        if (activeCode == null) return
        TinyMicrophone.start()
        _micEnabled.value = true
    }

    fun stopMicrophone() {
        TinyMicrophone.stop()
        _micEnabled.value = false
    }

    fun onKeepAwakeSettingChanged() {
        updateWakeLock()
    }

    // ===================== 会话与启动 =====================

    private fun setupSession(code: String) {
        val app = Global.appContext
        Global.terminalSession?.finishIfRunning()
        var created: TerminalSession? = null
        created = Global.newSession(onFinished = { exitCode ->
            val session = created
            if (session != null) {
                scope.launch {
                    handleSessionFinished(code, session, exitCode)
                }
            }
        })
        activeSession = created
        Global.setupEnvironment()
        val containerDir = "${app.dataDir.absolutePath}/$code"
        Global.sendCommand("export CONTAINER_DIR=$containerDir")
        val prootVariant = if (Global.useLegacyProot) "proot-classic" else "proot-latest"
        Global.sendCommand(
            "ln -sf ${app.filesDir.absolutePath}/applib/lib__bin__${prootVariant}__.so" +
                " ${app.filesDir.absolutePath}/bootstrap/bin/proot"
        )
    }

    private fun handleSessionFinished(code: String, session: TerminalSession, exitCode: Int) {
        if (activeSession !== session) return
        activeSession = null
        startJob?.cancel()
        startJob = null

        stopFeatureServices()
        killXServer()
        releaseWakeLock()
        currentConfig = null
        if (_runState.value.activeCode == code) {
            _runState.value = ContainerRunState.Idle
        }

        if (exitCode == -9) {
            if (isAppVisible) {
                val app = Global.appContext
                val intent = Intent(app, Signal9Activity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    app.startActivity(intent)
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot open Signal9Activity", e)
                }
            } else if (ContainerService.canPostNotifications(Global.appContext)) {
                ContainerService.showSignal9Notification(Global.appContext)
            }
        }
    }

    private fun stopFeatureServices() {
        TinyAudio.stop()
        TinyMicrophone.stop()
        _micEnabled.value = false
        TinyIpp.stop()
        TinyStorage.stop()
    }

    private fun updateWakeLock() {
        val app = Global.appContext
        val active = activeCode != null
        if (active && Global.keepAwake) {
            if (wakeLock?.isHeld != true) {
                try {
                    val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
                    val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tc4:container")
                    lock.setReferenceCounted(false)
                    lock.acquire()
                    wakeLock = lock
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to acquire wake lock, disabling keep_awake", e)
                    Global.keepAwake = false
                    wakeLock = null
                }
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                try {
                    it.release()
                } catch (_: Exception) {}
            }
        }
        wakeLock = null
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun launchContainer(code: String, config: Map<String, Any>) {
        val merged = collectEnabledOptions(config)
        merged.args.addAll(collectLstatCacheArgs(config))
        collectStorageArgs(config, merged.args)
        for (cmd in merged.preStartHostCommands) {
            Global.sendCommand(cmd)
        }

        val bootCmd = config["boot_command"] as? String ?: return
        val resolvedBootCmd = bootCmd
            .replace("\$EXTRA_ARGS", merged.args.joinToString(" "))
            .replace("\$EXTRA_PATH", merged.path.joinToString(":"))
            .replace("\$EXTRA_LD_LIBRARY_PATH", merged.ldLibraryPath.joinToString(":"))
            .replace("\$EXTRA_LD_PRELOAD", merged.ldPreload.joinToString(" "))
            .replace("\$EXTRA_ENV", merged.env.joinToString(" "))

        // 写入临时脚本文件，绕过 PTY 单行 4096 字节限制
        val bootScript = File("${Global.appContext.filesDir}/boot_${code}.sh")
        bootScript.writeText("exec $resolvedBootCmd")
        Global.sendCommand("source ${bootScript.absolutePath}")

        for (cmd in merged.postStartContainerCommands) {
            Global.sendCommand(cmd)
        }

        launchEnabledFeature(code, config)
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun launchEnabledFeature(code: String, config: Map<String, Any>) {
        val app = Global.appContext
        val features = config["feature"] as? List<Map<String, Any>> ?: emptyList()
        for (feature in features) {
            val type = feature["type"] as? String ?: continue
            if (feature["enabled"] as? Boolean != true) continue
            when (type) {
                "audio" -> {
                    TinyAudio.start()
                }
                "print" -> {
                    TinyIpp.start()
                }
                "storage" -> {
                    TinyStorage.start()
                }
                "webview" -> {
                    if (!Global.autoLaunchGui) continue
                    val link = feature["link"] as? String ?: continue
                    val command = feature["command"] as? String ?: continue
                    Global.sendCommand(command)
                    val port = extractPort(link)
                    Log.d(TAG, "webview: link=$link port=$port waiting for port...")
                    if (port == null) continue
                    if (!waitForPort(port)) {
                        Log.e(TAG, "webview: port=$port not ready, giving up")
                        continue
                    }
                    _navigationEvents.tryEmit(GuiNavigationEvent.OpenWebView(link))
                }
                "avnc" -> {
                    if (!Global.autoLaunchGui) continue
                    val link = feature["link"] as? String ?: continue
                    val command = feature["command"] as? String ?: continue
                    val adaptToScreenSize = feature["adapt_to_screen_size"] as? Boolean ?: continue
                    val scaleRatio = (feature["scale_ratio"] as? Number)?.toDouble() ?: continue
                    val useUnixSocket = feature["use_unix_socket"] as? Boolean ?: true
                    Global.sendCommand(command)
                    if (useUnixSocket) {
                        if (!waitForFile("${app.filesDir.absolutePath}/tmp/.tiny.vnc")) {
                            continue
                        }
                    } else {
                        val port = extractPort(link)
                        Log.d(TAG, "avnc: link=$link port=$port waiting for port...")
                        if (port == null) continue
                        if (!waitForPort(port)) {
                            Log.e(TAG, "avnc: port=$port not ready, giving up")
                            continue
                        }
                    }
                    _navigationEvents.tryEmit(
                        GuiNavigationEvent.OpenAvnc(link, adaptToScreenSize, scaleRatio, useUnixSocket)
                    )
                }
                "x11" -> {
                    if (!Global.autoLaunchGui) continue
                    val args = feature["args"] as? List<String> ?: continue
                    val command = feature["command"] as? String ?: continue
                    withContext(Dispatchers.Main) {
                        launchXServer(args, code)
                    }
                    if (!waitForFile("${app.filesDir.absolutePath}/tmp/.X11-unix/X${extractDisplay(args)}")) {
                        continue
                    }
                    Global.sendCommand(command)
                    _navigationEvents.tryEmit(GuiNavigationEvent.OpenX11)
                }
            }
        }
    }

    private fun launchXServer(xserverArgs: List<String>, code: String) {
        val app = Global.appContext
        val nativeDir = app.applicationInfo.nativeLibraryDir
        val loader = File(nativeDir, "lib__bin__x11_loader__.so")
        if (!loader.isFile) {
            Log.e(TAG, "x11: loader not found: ${loader.absolutePath}")
            return
        }
        if (xserverProcess?.isAlive == true) {
            Log.w(TAG, "x11: loader already running, skipping launch")
            return
        }

        val libXlorie = File(nativeDir, "libXlorie.so")
        val logFile = File(app.filesDir, "x11-loader.log")
        val tmpDir = File(app.filesDir, "tmp")
        tmpDir.mkdirs()
        // Use upstream's default app_process entry point (CmdEntryPoint) instead of the
        // native loader transport; the X server then runs with ART like upstream normally does.
        val transport = "app_process"
        val process = try {
            ProcessBuilder(listOf(loader.absolutePath) + xserverArgs)
                .directory(app.filesDir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
                .apply {
                    environment().apply {
                        put("TMPDIR", tmpDir.absolutePath)
                        put("XKB_CONFIG_ROOT", "${app.dataDir.absolutePath}/$code/usr/share/X11/xkb")
                        put("HOME", app.filesDir.absolutePath)
                        put("TERMUX_X11_APK", app.applicationInfo.sourceDir)
                        put("TERMUX_X11_PACKAGE", app.packageName)
                        put("TERMUX_X11_TRANSPORT", transport)
                        put("TERMUX_X11_LORIE_LIB", libXlorie.absolutePath)
                        put("TERMUX_X11_NO_DMABUF_IMPORT", "1")
                    }
                }
                .start()
        } catch (e: Exception) {
            Log.e(TAG, "x11: failed to start loader", e)
            return
        }
        xserverProcess = process
        Log.i(TAG, "x11: loader started, transport=$transport")
        scope.launch {
            val exitCode = withContext(Dispatchers.IO) {
                try {
                    process.waitFor()
                } catch (_: InterruptedException) {
                    -1
                }
            }
            Log.i(TAG, "x11: loader exited with code $exitCode")
            if (xserverProcess === process) {
                xserverProcess = null
            }
        }
    }

    private fun killXServer() {
        val process = xserverProcess
        xserverProcess = null
        if (process == null) return
        try {
            process.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "x11: failed to destroy loader", e)
        }
        scope.launch {
            try {
                if (!withContext(Dispatchers.IO) { process.waitFor(1, TimeUnit.SECONDS) }) {
                    process.destroyForcibly()
                }
            } catch (e: Exception) {
                Log.w(TAG, "x11: failed to stop loader cleanly", e)
                try {
                    process.destroyForcibly()
                } catch (_: Exception) {}
            }
        }
    }

    private fun extractDisplay(args: List<String>): String {
        for (arg in args) {
            if (arg.startsWith(":")) return arg.drop(1)
        }
        return "0"
    }

    @Suppress("UNCHECKED_CAST")
    private fun collectLstatCacheArgs(config: Map<String, Any>): List<String> {
        val features = config["feature"] as? List<Map<String, Any>> ?: return emptyList()
        val app = Global.appContext
        val cacheDir = app.filesDir.absolutePath
        val code = _runState.value.activeCode ?: return emptyList()
        val containerDir = "${app.dataDir.absolutePath}/$code"

        val result = mutableListOf<String>()
        for (feature in features) {
            val type = feature["type"] as? String ?: continue
            if (type != "lstat-cache") continue
            if (feature["enabled"] as? Boolean != true) continue
            val paths = feature["path"] as? List<String> ?: continue

            for (rawPath in paths) {
                val resolved = rawPath
                    .replace("\$CACHE_DIR", cacheDir)
                    .replace("\$CONTAINER_DIR", containerDir)

                val expanded = expandLstatPath(resolved)
                for (p in expanded) {
                    val escaped = p.replace(" ", "\\ ")
                    result.add("--assured-path=$escaped")
                }
            }
        }
        return result
    }

    private fun expandLstatPath(path: String): List<String> {
        val starIdx = path.indexOf('*')
        if (starIdx == -1) return listOf(path)

        val slashBeforeStar = path.lastIndexOf('/', starIdx)
        val slashAfterStar = path.indexOf('/', starIdx)

        val parentDir = if (slashBeforeStar >= 0) {
            path.substring(0, slashBeforeStar)
        } else {
            Log.w(TAG, "lstat-cache: * 前没有 /，无法定位父目录 : $path")
            return emptyList()
        }

        val suffix = if (slashAfterStar >= 0) path.substring(slashAfterStar) else ""

        val wildcardSegment = path.substring(
            slashBeforeStar + 1,
            if (slashAfterStar >= 0) slashAfterStar else path.length
        )

        val dir = File(parentDir)
        if (!dir.isDirectory) {
            Log.w(TAG, "lstat-cache: 父目录不存在 : $parentDir")
            return emptyList()
        }

        val pattern = globToRegex(wildcardSegment)
        return try {
            val files = dir.listFiles()
            if (files == null) {
                Log.w(TAG, "lstat-cache: 无法列出目录 : $parentDir")
                return emptyList()
            }
            val matched = files
                .filter { it.name != "." && it.name != ".." && pattern.matches(it.name) }
                .map { File(it.absolutePath + suffix) }
                .filter { candidate ->
                    val parent = candidate.parentFile ?: return@filter false
                    try {
                        parent.listFiles()?.any { it.name == candidate.name } ?: false
                    } catch (_: Exception) {
                        false
                    }
                }
                .map { it.absolutePath }
            if (matched.isNotEmpty()) {
                Log.i(TAG, "lstat-cache: $parentDir/*$suffix → ${matched.size} 个路径")
            } else {
                Log.w(TAG, "lstat-cache: 无匹配, $parentDir/*$suffix, ${files.size} 个候选")
            }
            matched
        } catch (e: SecurityException) {
            Log.w(TAG, "lstat-cache: 无权限 : $parentDir", e)
            emptyList()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun collectStorageArgs(config: Map<String, Any>, args: MutableList<String>) {
        val features = config["feature"] as? List<Map<String, Any>> ?: return
        val storageFeature = features.firstOrNull {
            (it["type"] as? String) == "storage" && it["enabled"] == true
        } ?: return

        args.add("--tiny-storage")

        val devices = TinyStorage.detectExternalStorage()
        for ((path, name) in devices) {
            args.add("--bind=$path:/mnt/$name")
        }
    }

    private fun globToRegex(glob: String): Regex {
        val parts = glob.split("*").map { Regex.escape(it) }
        return Regex("^${parts.joinToString(".*")}$")
    }

    @Suppress("UNCHECKED_CAST")
    private fun collectEnabledOptions(config: Map<String, Any>): MergedOptions {
        val rawOptions = config["options"] as? List<Map<String, Any>> ?: emptyList()
        return collectOptionsRecursive(rawOptions)
    }

    @Suppress("UNCHECKED_CAST")
    private fun collectOptionsRecursive(options: List<Map<String, Any>>): MergedOptions {
        val result = MergedOptions()
        for (option in options) {
            val type = option["type"] as? String ?: continue
            if (type == "options") {
                val subs = option["options"] as? List<Map<String, Any>> ?: emptyList()
                result += collectOptionsRecursive(subs)
            } else if (type == "option") {
                if (option["enabled"] as? Boolean == true) {
                    result += option
                }
            }
        }
        return result
    }

    private data class MergedOptions(
        val env: MutableList<String> = mutableListOf(),
        val path: MutableList<String> = mutableListOf(),
        val ldLibraryPath: MutableList<String> = mutableListOf(),
        val ldPreload: MutableList<String> = mutableListOf(),
        val args: MutableList<String> = mutableListOf(),
        val preStartHostCommands: MutableList<String> = mutableListOf(),
        val postStartContainerCommands: MutableList<String> = mutableListOf(),
        val postEndHostCommands: MutableList<String> = mutableListOf()
    ) {
        @Suppress("UNCHECKED_CAST")
        operator fun plusAssign(option: Map<String, Any>) {
            (option["env"] as? List<String>)?.let { env.addAll(it) }
            (option["path"] as? List<String>)?.let { path.addAll(it) }
            (option["ld_library_path"] as? List<String>)?.let { ldLibraryPath.addAll(it) }
            (option["ld_preload"] as? List<String>)?.let { ldPreload.addAll(it) }
            (option["args"] as? List<String>)?.let { args.addAll(it) }
            (option["pre_start_host_command"] as? String)?.let { preStartHostCommands.add(it) }
            (option["post_start_container_command"] as? String)?.let { postStartContainerCommands.add(it) }
            (option["post_end_host_command"] as? String)?.let { postEndHostCommands.add(it) }
        }

        operator fun plusAssign(other: MergedOptions) {
            env.addAll(other.env)
            path.addAll(other.path)
            ldLibraryPath.addAll(other.ldLibraryPath)
            ldPreload.addAll(other.ldPreload)
            args.addAll(other.args)
            preStartHostCommands.addAll(other.preStartHostCommands)
            postStartContainerCommands.addAll(other.postStartContainerCommands)
            postEndHostCommands.addAll(other.postEndHostCommands)
        }
    }

    private fun extractPort(link: String): Int? {
        val portRegex = Regex(":(\\d+)(?:/|$)")
        return portRegex.find(link)?.groupValues?.get(1)?.toIntOrNull()
    }

    private suspend fun waitForPort(port: Int, timeoutMs: Long = 15_000): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (checkTcpPort(port) || checkUdpPort(port)) {
                    return@withTimeoutOrNull true
                }
                delay(500)
            }
            return@withTimeoutOrNull false
        } ?: false
    }

    private fun checkTcpPort(port: Int): Boolean {
        return try {
            ServerSocket(port).close()
            false
        } catch (e: BindException) {
            true
        }
    }

    private fun checkUdpPort(port: Int): Boolean {
        return try {
            DatagramSocket(port).close()
            false
        } catch (e: BindException) {
            true
        }
    }

    private suspend fun waitForFile(filePath: String, timeoutMs: Long = 15_000): Boolean {
        val file = File(filePath)
        var timer = 0
        while (timeoutMs > timer) {
            if (file.exists()) return true
            delay(500)
            timer += 500
        }
        return false
    }
}
