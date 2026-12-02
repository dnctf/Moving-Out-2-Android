package com.dnctf.movingout2.runtime

import android.content.Context
import com.dnctf.movingout2.input.InputBridgeStatus
import com.dnctf.movingout2.input.RuntimeInputBridge
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Fail-closed policy for Wine prefix bootstrap. Only diagnostics appended by the current
 * wineboot invocation may block it; old log entries must not poison a later clean attempt.
 */
internal object WineBootstrapPolicy {
    private const val MAX_LOG_SCAN_BYTES = 2L * 1024L * 1024L

    fun logLength(file: File): Long =
        runCatching { if (file.isFile) file.length() else 0L }.getOrDefault(0L)

    fun hasNtdllLoadErrorSince(file: File, previousLength: Long): Boolean {
        if (!file.isFile) return false
        val appended = runCatching {
            RandomAccessFile(file, "r").use { log ->
                val length = log.length()
                // A truncated/rotated log starts a new current-attempt segment at byte zero.
                val start = if (previousLength >= 0L && previousLength <= length) previousLength else 0L
                val count = (length - start).coerceAtMost(MAX_LOG_SCAN_BYTES).toInt()
                ByteArray(count).also {
                    log.seek(start)
                    if (count > 0) log.readFully(it)
                }
            }
        }.getOrDefault(ByteArray(0)).toString(Charsets.UTF_8).lowercase()
        return appended.contains("could not load ntdll.so") ||
            (appended.contains("cannot dlopen") && appended.contains("ntdll.so"))
    }

    fun isSuccessful(exit: ExitResult, ntdllErrorReported: Boolean): Boolean =
        !exit.timedOut && exit.exitCode == 0 && !ntdllErrorReported
}

enum class WineSessionState {
    IDLE,
    VALIDATING_PREFLIGHT,
    BOOTSTRAPPING_PREFIX,
    STARTING_WINESERVER,
    LAUNCHING_TARGET,
    RUNNING,
    STOPPING,
    STOPPED,
    FAILED
}

object WineSessionStateTransitions {
    private val allowed = mapOf(
        WineSessionState.IDLE to setOf(WineSessionState.VALIDATING_PREFLIGHT),
        WineSessionState.VALIDATING_PREFLIGHT to setOf(WineSessionState.BOOTSTRAPPING_PREFIX, WineSessionState.FAILED, WineSessionState.STOPPING),
        WineSessionState.BOOTSTRAPPING_PREFIX to setOf(WineSessionState.STARTING_WINESERVER, WineSessionState.FAILED, WineSessionState.STOPPING),
        WineSessionState.STARTING_WINESERVER to setOf(WineSessionState.LAUNCHING_TARGET, WineSessionState.FAILED, WineSessionState.STOPPING),
        WineSessionState.LAUNCHING_TARGET to setOf(WineSessionState.RUNNING, WineSessionState.FAILED, WineSessionState.STOPPING),
        WineSessionState.RUNNING to setOf(WineSessionState.STOPPING, WineSessionState.FAILED),
        WineSessionState.STOPPING to setOf(WineSessionState.STOPPED, WineSessionState.FAILED),
        WineSessionState.STOPPED to setOf(WineSessionState.IDLE, WineSessionState.VALIDATING_PREFLIGHT),
        WineSessionState.FAILED to setOf(WineSessionState.IDLE, WineSessionState.VALIDATING_PREFLIGHT, WineSessionState.STOPPING, WineSessionState.STOPPED)
    )

    fun canTransition(from: WineSessionState, to: WineSessionState): Boolean =
        to in allowed[from].orEmpty()

    fun transition(from: WineSessionState, to: WineSessionState): WineSessionState {
        require(canTransition(from, to)) { "Invalid wine session transition: $from -> $to" }
        return to
    }
}

interface SessionProcessRunner {
    fun start(
        executable: File,
        args: List<String>,
        environment: Map<String, String>,
        workingDirectory: File?,
        tag: String
    ): ProcessResult

    fun probeWineserverReady(
        box64Executable: File,
        wineserverExecutable: File,
        prefix: File,
        environment: Map<String, String>,
        timeoutMs: Long
    ): Boolean
}

class DefaultSessionProcessRunner(
    private val diagnostics: RuntimeDiagnostics,
    private val logFile: File? = null,
    private val runtimeProcessLogFile: File? = null
) : SessionProcessRunner {
    private val fileLock = Any()

    override fun start(
        executable: File,
        args: List<String>,
        environment: Map<String, String>,
        workingDirectory: File?,
        tag: String
    ): ProcessResult {
        require(executable.exists() && executable.isFile && executable.canExecute()) {
            "Executable missing or not executable: $executable"
        }
        val builder = ProcessBuilder(listOf(executable.absolutePath) + args)
        workingDirectory?.let { builder.directory(it) }
        builder.environment().putAll(environment)
        val process = builder.start()
        val pid = RuntimeProcess.parsePidSafely(process.toString())
        val started = System.nanoTime()

        val stdoutThread = pipeReader(process.inputStream, "$tag-stdout", RuntimeDiagnostic.Severity.INFO, tag)
        val stderrThread = pipeReader(process.errorStream, "$tag-stderr", RuntimeDiagnostic.Severity.ERROR, tag)
        stdoutThread.start()
        stderrThread.start()

        recordStructured(RuntimeDiagnostic.Severity.INFO, tag, "Started ${executable.name}; PID=${pid ?: "unknown"}")
        return ProcessResult(process, pid, stdoutThread, stderrThread, started)
    }

    override fun probeWineserverReady(
        box64Executable: File,
        wineserverExecutable: File,
        prefix: File,
        environment: Map<String, String>,
        timeoutMs: Long
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        val socketProbeCommand = WineLaunchCommand.wineserverProbeArguments(wineserverExecutable.absolutePath)

        while (System.currentTimeMillis() < deadline) {
            // Check 1: Wineserver socket directory inside prefix
            val wineServerDir = File(prefix, ".wine")
            val socketFound = wineServerDir.listFiles()?.any {
                it.name.startsWith("server-") || it.name.startsWith("wineserver-")
            } == true
            if (socketFound) return true

            // Check 2: Signal 0 probe via wineserver -k0
            try {
                val probeBuilder = ProcessBuilder(listOf(box64Executable.absolutePath) + socketProbeCommand)
                probeBuilder.environment().putAll(environment)
                val probeProc = probeBuilder.start()
                val exited = probeProc.waitFor(200, TimeUnit.MILLISECONDS)
                if (exited && probeProc.exitValue() == 0) {
                    return true
                }
            } catch (_: Exception) {
                // Ignore transient probe errors during startup
            }

            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun pipeReader(stream: java.io.InputStream, threadName: String, severity: RuntimeDiagnostic.Severity, tag: String) =
        Thread({
            runCatching {
                stream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        recordStructured(severity, tag, line)
                    }
                }
            }.onFailure {
                recordStructured(RuntimeDiagnostic.Severity.WARNING, tag, "Reader error: ${it.message}")
            }
        }, threadName).apply { isDaemon = true }

    private fun recordStructured(severity: RuntimeDiagnostic.Severity, tag: String, message: String) {
        val formattedMessage = "[$tag] $message"
        diagnostics.record(RuntimeDiagnostic(severity, tag, formattedMessage))
        listOfNotNull(logFile, runtimeProcessLogFile).forEach { file ->
            synchronized(fileLock) {
                runCatching {
                    file.parentFile?.mkdirs()
                    if (file.exists() && file.length() >= 2L * 1024L * 1024L) {
                        val rotated = File(file.parentFile, file.name + ".1")
                        if (rotated.exists()) rotated.delete()
                        if (!file.renameTo(rotated)) file.delete()
                    }
                    FileWriter(file, true).use { writer ->
                        writer.write("[${System.currentTimeMillis()}] $formattedMessage\n")
                    }
                }
            }
        }
    }
}

class WineSessionSupervisor(
    private val context: Context,
    val bundleRoot: File,
    val gameId: String = "moving-out-2",
    private val diagnostics: RuntimeDiagnostics = RuntimeDiagnostics(),
    private val runner: SessionProcessRunner = DefaultSessionProcessRunner(
        diagnostics,
        File(context.filesDir, "diagnostics/wine_session.log"),
        File(context.filesDir, "diagnostics/native-runtime.log")
    ),
    private val onSessionFinished: (() -> Unit)? = null
) {
    val prefix: File = File(context.filesDir, "wine_prefixes/$gameId")
    private val sharedInput: File = File(context.filesDir, "xinput_shm.bin")
    private val stateRef = AtomicReference(WineSessionState.IDLE)
    private val validator = RuntimeBundleValidator()
    private val inputBridge = RuntimeInputBridge()
    @Volatile private var activeBox64Executable: File? = null
    @Volatile private var activeSessionEnvironment: Map<String, String>? = null
    private val execProbe = AndroidExecCapabilityProbe(context, diagnostics)
    private val stageLog = RuntimeStageDiagnostics(context)

    @Volatile var wineserverProcess: ProcessResult? = null
        private set
    @Volatile var targetProcess: ProcessResult? = null
        private set
    @Volatile private var watchdogThread: Thread? = null
    @Volatile private var readerHeartbeatThread: Thread? = null

    val state: WineSessionState
        get() = stateRef.get()

    /** Runtime input status is based on the Wine XInput reader, not process startup alone. */
    fun inputBridgeStatus(): InputBridgeStatus = inputBridge.status

    @Synchronized
    fun startSession(gameExe: File, options: WineLaunchOptions = WineLaunchOptions()): Boolean {
        val current = stateRef.get()
        if (current != WineSessionState.IDLE && current != WineSessionState.STOPPED && current != WineSessionState.FAILED) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.WARNING, "supervisor", "Cannot start from state $current"))
            return false
        }

        stageLog.event("STAGE_2_RUNTIME_EXTRACT", "VERIFY_NATIVE_LIB_DIR", mapOf(
            "nativeLibraryDir" to context.applicationInfo.nativeLibraryDir,
            "processGroupLauncher" to File(context.applicationInfo.nativeLibraryDir ?: "", "libmo2_process_group.so").let { "exists=${it.isFile},executable=${it.canExecute()}" }
        ))
        // 1. VALIDATING_PREFLIGHT
        transitionTo(WineSessionState.VALIDATING_PREFLIGHT)
        val report = validator.validate(bundleRoot)
        if (!report.isReady) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Preflight failed: ${report.blockers.joinToString()}"))
            transitionTo(WineSessionState.FAILED)
            return false
        }

        val box64Candidate = report.box64 ?: run {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Box64 executable unavailable"))
            transitionTo(WineSessionState.FAILED)
            return false
        }

        val capability = execProbe.probe(box64Candidate)
        if (!capability.allowed) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Box64 exec probe disallowed: ${capability.detail}"))
            transitionTo(WineSessionState.FAILED)
            return false
        }
        val activeBox64 = capability.executable ?: box64Candidate
        activeBox64Executable = activeBox64
        stageLog.event("STAGE_2_RUNTIME_EXTRACT", "BOX64_RESOLVED", mapOf("path" to activeBox64.absolutePath, "exists" to activeBox64.isFile, "executable" to activeBox64.canExecute(), "execCapability" to capability.capability))

        val wineCandidate = report.wine64 ?: run {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Wine64 binary unavailable"))
            transitionTo(WineSessionState.FAILED)
            return false
        }
        val wineserverCandidate = WineServerResolver.resolve(bundleRoot) ?: run {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "wineserver binary unavailable"))
            transitionTo(WineSessionState.FAILED)
            return false
        }

        if (!gameExe.isFile || !RuntimeBinaryInspector.matches(gameExe, RuntimeBinaryInspector.PE32_PLUS_X86_64)) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Game executable missing or not valid x64 PE: ${gameExe.absolutePath}"))
            transitionTo(WineSessionState.FAILED)
            return false
        }

        // 2. BOOTSTRAPPING_PREFIX
        transitionTo(WineSessionState.BOOTSTRAPPING_PREFIX)
        val bootstrapOk = bootstrapPrefix(activeBox64, wineCandidate, report.libraryDirectory, report.guestGlibcDirectory)
        if (!bootstrapOk) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Prefix bootstrap failed"))
            transitionTo(WineSessionState.FAILED)
            return false
        }

        // Setup input IPC & DLLs
        try {
            deployXInputDlls()
            if (options.useDxvk) {
                val deployedDxvk = RuntimeDllDeployment.deployDxvk(
                    bundleRoot,
                    File(prefix, "drive_c/windows/system32")
                )
                diagnostics.record(RuntimeDiagnostic(
                    RuntimeDiagnostic.Severity.INFO,
                    "dxvk-deployment",
                    "Deployed and revalidated native DXVK DLLs into Wine system32: " +
                        deployedDxvk.joinToString { "${it.name}(${it.length()} bytes)" }
                ))
            } else {
                diagnostics.record(RuntimeDiagnostic(
                    RuntimeDiagnostic.Severity.WARNING,
                    "dxvk-deployment",
                    "DXVK disabled by launch profile; Wine will use its builtin D3D11 implementation."
                ))
            }
            configureWinePrefixRegistry()
        } catch (error: Exception) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Wine prefix DLL deployment failed: ${error.message}"))
            transitionTo(WineSessionState.FAILED)
            return false
        }
        sharedInput.parentFile?.mkdirs()
        if (!sharedInput.exists()) sharedInput.writeBytes(ByteArray(128))
        if (!inputBridge.isNativeAvailable() || !inputBridge.initialize(sharedInput.absolutePath)) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor",
                "Native XInput shared-memory bridge is unavailable; refusing to start a session without controller IPC."))
            transitionTo(WineSessionState.FAILED)
            return false
        }
        // Snapshot the current counter so an earlier Wine process cannot satisfy this session.
        inputBridge.beginRuntimeSession()
        diagnostics.record(RuntimeDiagnostic(
            RuntimeDiagnostic.Severity.INFO,
            "input-bridge",
            "MO2X transport ready; waiting for a fresh Wine XInput reader heartbeat."
        ))

        // Build environment
        val hostLibDir = File(context.applicationInfo.nativeLibraryDir ?: context.applicationInfo.dataDir)
        val env = WineLaunchCommand.environment(
            prefix = prefix,
            sharedInput = sharedInput,
            hostLibraryDirectory = hostLibDir,
            fpsCap = options.fpsCap,
            guestLibraryDirectory = report.libraryDirectory,
            guestGlibcDirectory = report.guestGlibcDirectory,
            guestBinaryDirectory = wineCandidate.parentFile,
            dxvkDirectory = File(bundleRoot, "dxvk/x64").takeIf { options.useDxvk && it.isDirectory },
            useDxvk = options.useDxvk
        ).toMutableMap()
        env.putAll(options.environmentOverrides)
        activeSessionEnvironment = env.toMap()
        val overrides = env["WINEDLLOVERRIDES"].orEmpty()
        val shmLayout = runCatching { sharedInput.length() }.getOrDefault(-1L)
        val system32 = File(prefix, "drive_c/windows/system32")
        val xinputDllsPresent = listOf("xinput1_3.dll", "xinput1_4.dll", "xinput9_1_0.dll").all { File(system32, it).let { dll -> dll.isFile && dll.length() > 0L } }
        val envOk = env["WINEPREFIX"] == prefix.absolutePath && !env["WINEDLLPATH"].isNullOrBlank() && env["WINEDLLOVERRIDES"]?.contains("steam_api64=b") == true &&
            listOf("xinput1_3", "xinput1_4", "xinput9_1_0").all { overrides.contains(it) } &&
            !env["BOX64_LD_LIBRARY_PATH"].isNullOrBlank() && shmLayout == 128L && xinputDllsPresent
        stageLog.event("STAGE_3_ENV_CONTRACT", if (envOk) "PASS" else "FAIL", mapOf(
            "WINEPREFIX" to env["WINEPREFIX"], "WINEDLLPATH" to env["WINEDLLPATH"], "WINEDLLPATHConfigured" to !env["WINEDLLPATH"].isNullOrBlank(),
            "BOX64_LD_LIBRARY_PATH" to env["BOX64_LD_LIBRARY_PATH"], "WINEDLLOVERRIDES" to overrides,
            "steam_api64_b" to overrides.contains("steam_api64=b"), "xinputOverrides" to listOf("xinput1_3","xinput1_4","xinput9_1_0").all { overrides.contains(it) },
            "mo2xBytes" to shmLayout, "xinputDllsPresent" to xinputDllsPresent, "contractValid" to envOk
        ))
        if (!envOk) {
            releaseInputBridgeAfterFailedStart()
            transitionTo(WineSessionState.FAILED)
            return false
        }

        // 3. STARTING_WINESERVER
        transitionTo(WineSessionState.STARTING_WINESERVER)
        val wineserverArgs = WineLaunchCommand.wineserverArguments(wineserverCandidate.absolutePath)
        val serverProc = try {
            runner.start(activeBox64, wineserverArgs, env, prefix, "WINESERVER")
        } catch (e: Exception) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Failed to start wineserver: ${e.message}"))
            releaseInputBridgeAfterFailedStart()
            transitionTo(WineSessionState.FAILED)
            return false
        }
        wineserverProcess = serverProc

        // Readiness probe
        val probeStarted = System.nanoTime()
        val isReady = runner.probeWineserverReady(activeBox64, wineserverCandidate, prefix, env, timeoutMs = 8000)
        val probeLatencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - probeStarted)
        stageLog.event("STAGE_4_WINE_BOOTSTRAP", if (isReady && serverProc.process.isAlive) "WINESERVER_READY" else "WINESERVER_FAILED", mapOf("probeLatencyMs" to probeLatencyMs, "ready" to isReady, "serverAlive" to serverProc.process.isAlive, "pid" to serverProc.pid, "pgid" to "not-exposed-by-current-launcher"))
        if (!isReady || !serverProc.process.isAlive) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Wineserver readiness probe timed out or server died"))
            reapWineserver(activeBox64, wineserverCandidate, env)
            releaseInputBridgeAfterFailedStart()
            transitionTo(WineSessionState.FAILED)
            return false
        }

        // 4. LAUNCHING_TARGET
        transitionTo(WineSessionState.LAUNCHING_TARGET)
        val zPath = WineLaunchCommand.toWineZPath(gameExe.absolutePath)
        val targetArgs = WineLaunchCommand.arguments(wineCandidate.absolutePath, zPath, options.width, options.height)
        val targetProc = try {
            runner.start(activeBox64, targetArgs, env, gameExe.parentFile ?: prefix, "BOX64-WINE")
        } catch (e: Exception) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Failed to launch target game: ${e.message}"))
            reapWineserver(activeBox64, wineserverCandidate, env)
            releaseInputBridgeAfterFailedStart()
            transitionTo(WineSessionState.FAILED)
            return false
        }
        targetProcess = targetProc

        // 5. RUNNING & Crash Coupling Watchdog
        transitionTo(WineSessionState.RUNNING)
        startReaderHeartbeatMonitor(targetProc)
        startCrashCouplingWatchdog(activeBox64, wineserverCandidate, env)
        return true
    }

    private fun bootstrapPrefix(box64: File, wine: File, guestLibraryDirectory: File?, guestGlibcDirectory: File?): Boolean {
        val systemReg = File(prefix, "system.reg")
        val system32 = File(prefix, "drive_c/windows/system32")
        system32.mkdirs()

        if (systemReg.isFile) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.INFO, "supervisor", "Existing WINEPREFIX validated at ${prefix.absolutePath}"))
            return true
        }

        diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.INFO, "supervisor", "Initializing new WINEPREFIX at ${prefix.absolutePath}"))
        stageLog.event("STAGE_4_WINE_BOOTSTRAP", "WINEBOOT_START", mapOf("prefix" to prefix.absolutePath, "wine" to wine.absolutePath, "ntdllPath" to File(wine.parentFile?.parentFile, "lib/wine/x86_64-unix/ntdll.so").absolutePath))
        val bootArgs = WineLaunchCommand.winebootArguments(wine.absolutePath)
        val env = buildMap {
            put("WINEPREFIX", prefix.absolutePath)
            guestLibraryDirectory?.takeIf { it.isDirectory && it.canRead() }?.let { put("WINEDLLPATH", it.absolutePath) }
            put("WINEDLLOVERRIDES", "xinput1_3,xinput1_4,xinput9_1_0=n,b;steam_api64=b")
            put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir ?: context.applicationInfo.dataDir)
            put("BOX64_PATH", wine.parentFile?.absolutePath.orEmpty())
            put("BOX64_DYNAREC", "1")
            WineLaunchCommand.guestLibrarySearchPath(guestGlibcDirectory, guestLibraryDirectory)?.let {
                put("BOX64_LD_LIBRARY_PATH", it)
            }
        }

        return try {
            val nativeLog = File(context.filesDir, "diagnostics/native-runtime.log")
            val nativeLogStart = WineBootstrapPolicy.logLength(nativeLog)
            val proc = runner.start(box64, bootArgs, env, prefix, "BOX64-WINE")
            val exit = proc.waitFor(20000)
            // waitFor() observes process exit; join both pipe readers so the current attempt's
            // final stderr/stdout lines are flushed before the bootstrap gate inspects the log.
            runCatching {
                proc.stdoutThread.join(250L)
                proc.stderrThread.join(250L)
            }
            val ntdllErrorReported = WineBootstrapPolicy.hasNtdllLoadErrorSince(nativeLog, nativeLogStart)
            val bootstrapSucceeded = WineBootstrapPolicy.isSuccessful(exit, ntdllErrorReported)
            val ntdllStatus = if (ntdllErrorReported) "FAILED_ERROR_REPORTED" else if (bootstrapSucceeded) "NO_NTDLL_LOAD_ERROR_REPORTED" else "UNKNOWN"
            stageLog.event("STAGE_4_WINE_BOOTSTRAP", if (bootstrapSucceeded) "WINEBOOT_PASS" else "WINEBOOT_FAIL", mapOf("pid" to exit.pid, "exitCode" to exit.exitCode, "timedOut" to exit.timedOut, "durationMs" to exit.durationMs, "ntdllLoadStatus" to ntdllStatus))
            if (!bootstrapSucceeded) {
                val reason = when {
                    exit.timedOut -> "timed out"
                    ntdllErrorReported -> "reported an ntdll.so load error"
                    exit.exitCode == null -> "exit code unavailable"
                    else -> "exit=${exit.exitCode}"
                }
                diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "wineboot initialization failed: $reason"))
                false
            } else {
                diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.INFO, "supervisor", "wineboot prefix bootstrap completed successfully"))
                true
            }
        } catch (e: Exception) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "wineboot invocation threw: ${e.message}"))
            false
        }
    }

    private fun configureWinePrefixRegistry() {
        val userReg = File(prefix, "user.reg")
        if (!userReg.isFile) {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.WARNING, "supervisor", "Wine user.reg not present after wineboot; registry tuning skipped."))
            return
        }
        val current = runCatching { userReg.readText() }.getOrDefault("")
        val marker = "[Software\\Wine\\Direct3D]"
        if (!current.contains(marker)) {
            userReg.appendText(
                "\n[Software\\Wine\\Direct3D]\n" +
                    "\"csmt\"=\"enabled\"\n" +
                    "\n[Software\\Wine\\WineDbg]\n" +
                    "\"ShowCrashDialog\"=dword:00000000\n"
            )
        }
    }

    private fun deployXInputDlls() {
        val system32 = File(prefix, "drive_c/windows/system32")
        system32.mkdirs()
        for (dll in listOf("xinput1_3.dll", "xinput1_4.dll", "xinput9_1_0.dll", "vcruntime140.dll", "vcruntime140_1.dll", "msvcp140.dll")) {
            val dest = File(system32, dll)
            val bundleDll = when (dll) {
                "xinput1_3.dll", "xinput1_4.dll", "xinput9_1_0.dll" -> File(bundleRoot, "xinput/$dll").takeIf { it.isFile } ?: File(bundleRoot, "wine/lib/wine/x86_64-windows/$dll")
                else -> File(bundleRoot, "wine/lib/wine/x86_64-windows/$dll")
            }
            when {
                bundleDll.isFile -> bundleDll.copyTo(dest, overwrite = true)
                File(context.filesDir, "runtime/$dll").isFile ->
                    File(context.filesDir, "runtime/$dll").copyTo(dest, overwrite = true)
                else -> context.assets.open("runtime/$dll").use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
            }
            if (!dest.isFile || dest.length() <= 0L) {
                throw IOException("Required Wine system32 DLL was not installed: $dll")
            }
        }
    }

    /**
     * Polls the native MO2X header while the supervised Wine target is alive. A running
     * Box64/Wine process is not enough: CONNECTED requires the in-prefix XInput DLL to
     * increment the shared reader counter during this session.
     */
    private fun startReaderHeartbeatMonitor(process: ProcessResult) {
        stopReaderHeartbeatMonitor()
        readerHeartbeatThread = Thread({
            var previous = inputBridge.status
            while (process.process.isAlive &&
                stateRef.get() == WineSessionState.RUNNING &&
                !Thread.currentThread().isInterrupted
            ) {
                inputBridge.refreshRuntimeConnectionFromReader()
                val current = inputBridge.status
                if (current != previous) {
                    diagnostics.record(RuntimeDiagnostic(
                        RuntimeDiagnostic.Severity.INFO,
                        "input-bridge",
                        "Wine XInput reader status changed: $current."
                    ))
                    previous = current
                }
                try {
                    Thread.sleep(200L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            inputBridge.endRuntimeSession()
            val finalStatus = inputBridge.status
            if (finalStatus != previous) {
                diagnostics.record(RuntimeDiagnostic(
                    RuntimeDiagnostic.Severity.INFO,
                    "input-bridge",
                    "Wine target ended; reader status is $finalStatus."
                ))
            }
        }, "mo2x-reader-monitor").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopReaderHeartbeatMonitor() {
        val thread = readerHeartbeatThread ?: return
        readerHeartbeatThread = null
        thread.interrupt()
        if (thread !== Thread.currentThread()) {
            runCatching { thread.join(1000L) }
        }
    }

    /** Releases a mapping if startup fails after native IPC initialization. */
    private fun releaseInputBridgeAfterFailedStart() {
        stopReaderHeartbeatMonitor()
        runCatching { inputBridge.neutralizeAllPlayers() }
        runCatching { inputBridge.destroy() }
    }

    private fun startCrashCouplingWatchdog(
        box64: File,
        wineserver: File,
        env: Map<String, String>
    ) {
        watchdogThread = Thread({
            val sProc = wineserverProcess
            val tProc = targetProcess

            while (stateRef.get() == WineSessionState.RUNNING) {
                // If wineserver crashed while running, kill target
                if (sProc != null && !sProc.process.isAlive) {
                    diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.ERROR, "supervisor", "Wineserver process terminated unexpectedly; crash-coupling terminating game target."))
                    tProc?.stop(gracePeriodMs = 200)
                    shutdownAll(box64, wineserver, env, markFailed = true)
                    onSessionFinished?.invoke()
                    break
                }

                // If target exited, reap wineserver
                if (tProc != null && !tProc.process.isAlive) {
                    val exit = runCatching { tProc.process.exitValue() }.getOrNull()
                    val failed = exit != null && exit != 0
                    diagnostics.record(RuntimeDiagnostic(
                        if (failed) RuntimeDiagnostic.Severity.ERROR else RuntimeDiagnostic.Severity.INFO,
                        "supervisor",
                        "Game target exited with code $exit; reaping wineserver."
                    ))
                    shutdownAll(box64, wineserver, env, markFailed = failed)
                    onSessionFinished?.invoke()
                    break
                }

                try {
                    Thread.sleep(150)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }, "mo2-supervisor-watchdog").apply { isDaemon = true; start() }
    }

    fun neutralizeInputForLifecycle() {
        val neutralized = runCatching { inputBridge.neutralizeAllPlayers() }.getOrDefault(false)
        diagnostics.record(RuntimeDiagnostic(
            if (neutralized) RuntimeDiagnostic.Severity.INFO else RuntimeDiagnostic.Severity.WARNING,
            "supervisor",
            "Activity lifecycle input neutralization completed; success=$neutralized."
        ))
    }

    fun onAppBackgrounded() {
        diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.INFO, "supervisor", "App backgrounded; initiating idempotent shutdown."))
        shutdownAll()
    }

    @Synchronized
    fun shutdownAll(
        box64Override: File? = null,
        wineserverOverride: File? = null,
        envOverride: Map<String, String>? = null,
        markFailed: Boolean = false
    ): Boolean {
        val curr = stateRef.get()
        if (curr == WineSessionState.STOPPED || curr == WineSessionState.IDLE) return true
        if (curr != WineSessionState.STOPPING) {
            transitionTo(WineSessionState.STOPPING)
        }

        // Stop the reader before unmapping the shared memory it polls.
        stopReaderHeartbeatMonitor()

        // 1. Neutralize input
        inputBridge.neutralizeAllPlayers()

        // 2. Stop target process
        targetProcess?.let { p ->
            p.stop(gracePeriodMs = 500)
            if (p.process.isAlive) {
                p.process.destroyForcibly()
            }
        }
        targetProcess = null

        // 3. Stop wineserver process via wineserver -k + destroyForcibly fallback
        val b64 = box64Override ?: activeBox64Executable
        val ws = wineserverOverride ?: WineServerResolver.resolve(bundleRoot)
        val env = envOverride ?: activeSessionEnvironment ?: mapOf("WINEPREFIX" to prefix.absolutePath)
        if (b64 != null && ws != null) {
            reapWineserver(b64, ws, env)
        } else {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.WARNING, "supervisor", "Skipping wineserver cleanup: no validated nativeLibraryDir Box64 executable is retained."))
        }
        wineserverProcess?.let { sp ->
            if (sp.process.isAlive) {
                sp.stop(gracePeriodMs = 300)
                if (sp.process.isAlive) sp.process.destroyForcibly()
            }
        }
        wineserverProcess = null

        // 4. Destroy input bridge
        inputBridge.destroy()

        // 5. Final state
        transitionTo(if (markFailed) WineSessionState.FAILED else WineSessionState.STOPPED)
        diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.INFO, "supervisor", "Session shutdown completed successfully."))
        return true
    }

    private fun reapWineserver(box64: File, wineserver: File, env: Map<String, String>) {
        runCatching {
            val killArgs = WineLaunchCommand.wineserverKillArguments(wineserver.absolutePath)
            val proc = runner.start(box64, killArgs, env, prefix, "WINESERVER")
            proc.waitFor(2000)
        }
    }

    private fun transitionTo(next: WineSessionState) {
        val prev = stateRef.get()
        if (WineSessionStateTransitions.canTransition(prev, next)) {
            stateRef.set(next)
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.INFO, "supervisor", "State transitioned: $prev -> $next"))
        } else {
            diagnostics.record(RuntimeDiagnostic(RuntimeDiagnostic.Severity.WARNING, "supervisor", "Ignoring invalid transition: $prev -> $next"))
        }
    }
}
