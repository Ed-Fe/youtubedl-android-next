package org.foss.youtube.next

import android.content.Context
import android.os.Process.sendSignal
import android.util.Log
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.collections.set
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.io.FileUtils
import org.foss.youtube.common.prefs.SharedPrefsHelper
import org.foss.youtube.common.prefs.SharedPrefsHelper.update
import org.foss.youtube.common.prefs.Unpack.untarXz
import org.foss.youtube.next.mapper.VideoInfo

object YoutubeDL {
    @Volatile
    private var initialized = false
    private var pythonPath: File? = null
    private var ytdlpPath: File? = null
    private var binDir: File? = null
    private var ENV_LD_LIBRARY_PATH: String? = null
    private var ENV_SSL_CERT_FILE: String? = null
    private var ENV_PYTHONHOME: String? = null
    private var TMPDIR: String = ""
    private val updateMutex = Mutex()
    private val initMutex = Mutex()

    private class ProcessEntry(
        val process: Process,
        @Volatile var pid: Int? = null,
        @Volatile var cancelling: Boolean = false
    )

    private val processes = ConcurrentHashMap<UUID, ProcessEntry>()

    /**
     * Initializes the bundled Python runtime and yt-dlp. No FFmpeg, FFprobe or external downloader is required.
     */
    suspend fun initializeLib(appContext: Context) = withContext(Dispatchers.IO) {
        initMutex.withLock {
            if (initialized) return@withLock
            val baseDir = File(appContext.noBackupFilesDir, baseName)
            if (!baseDir.exists()) baseDir.mkdir()
            val packagesDir = File(baseDir, packagesRoot)
            binDir = File(appContext.applicationInfo.nativeLibraryDir)
            pythonPath = File(binDir, pythonBinName)
            val pythonDir = File(packagesDir, pythonDirName)
            val ytdlpDir = File(baseDir, ytdlpDirName)
            ytdlpPath = File(ytdlpDir, ytdlpBin)
            ENV_LD_LIBRARY_PATH = pythonDir.absolutePath + "/usr/lib" + ":" +
                binDir!!.absolutePath
            ENV_SSL_CERT_FILE = pythonDir.absolutePath + "/usr/lib/python3.14/site-packages/certifi/cacert.pem"
            ENV_PYTHONHOME = pythonDir.absolutePath + "/usr"
            TMPDIR = appContext.cacheDir.absolutePath
            initPython(appContext, pythonDir)
            FileUtils.deleteQuietly(File(packagesDir, "aria2c"))
            initYtdlp(appContext, ytdlpDir)
            initialized = true
        }
    }

    internal fun initYtdlp(appContext: Context, ytdlpDir: File) {
        if (!ytdlpDir.exists()) ytdlpDir.mkdirs()
        val ytdlpBinary = File(ytdlpDir, ytdlpBin)
        val ytdlpVersion = bundledEngineVersion
        if (!ytdlpBinary.exists() || shouldUpdateYtdlp(appContext, ytdlpVersion)) {
            FileUtils.deleteQuietly(ytdlpBinary)
            try {
                val inputStream =
                    /* will be renamed to yt-dlp */
                    appContext.resources.openRawResource(R.raw.ytdlp)
                FileUtils.copyInputStreamToFile(inputStream, ytdlpBinary)
            } catch (e: Exception) {
                FileUtils.deleteQuietly(ytdlpDir)
                throw YoutubeDLException("failed to initialize", e)
            }
            updateYtdlp(appContext, ytdlpVersion)
        }
    }

    private fun shouldUpdateYtdlp(appContext: Context, version: String): Boolean =
        version != SharedPrefsHelper[appContext, ytdlpLibVersion]

    private fun updateYtdlp(appContext: Context, version: String) {
        update(appContext, ytdlpLibVersion, version)
    }

    private fun initPython(appContext: Context, pythonDir: File) {
        val pythonLib = File(binDir, pythonLibName)
        // using size of lib as version
        val pythonSize = pythonLib.length().toString()

        if (!pythonDir.exists() || shouldUpdatePython(appContext, pythonSize)) {
            FileUtils.deleteQuietly(pythonDir)
            pythonDir.mkdirs()

            try {
                untarXz(pythonLib, pythonDir)
            } catch (e: Exception) {
                FileUtils.deleteQuietly(pythonDir)
                throw YoutubeDLException("failed to initialize", e)
            }

            updatePython(appContext, pythonSize)
        }
    }

    private fun shouldUpdatePython(appContext: Context, version: String): Boolean =
        version != SharedPrefsHelper[appContext, pythonLibVersion]

    private fun updatePython(appContext: Context, version: String) {
        update(appContext, pythonLibVersion, version)
    }

    private fun assertInit() {
        check(initialized) { "instance not initialized" }
    }

    private fun ignoreErrors(request: YoutubeDLRequest, out: String): Boolean =
        request.hasOption("--dump-json") && out.isNotEmpty() && request.hasOption("--ignore-errors")

    private fun waitForIdRelease(processId: UUID, timeout: Long = 2000L, confirmation: Long = 50L): Boolean {
        val deadline = System.currentTimeMillis() + timeout
        while (System.currentTimeMillis() < deadline) {
            if (!processes.containsKey(processId)) return true
            Thread.sleep(confirmation)
        }
        return !processes.containsKey(processId)
    }

    private fun lingeringProcessTermination(entry: ProcessEntry) {
        val pid = entry.pid
        if (pid != null) {
            destroyChildProcesses(pid)
            sendSignal(pid, 9)
        } else {
            entry.process.destroy()
        }
    }

    private fun readPidFile(pidFile: File): Int? {
        repeat(50) {
            val pid = if (pidFile.exists()) pidFile.readText().trim().toIntOrNull() else null
            if (pid != null) return pid
            Thread.sleep(50)
        }
        return null
    }

    /**
     For apps that use this library, this function is to be called when cancelling the process.
     Usually you would have an ID that reefers to the `WorkManager` ID that you would have.

     Check the example app code of the library for the optimal integration.
     */
    fun destroyProcessById(id: UUID): Boolean {
        val entry = processes[id] ?: return false
        Log.d("YoutubeDLRace", "cancel requested id=$id")

        entry.cancelling = true
        return try {
            lingeringProcessTermination(entry)
            true
        } catch (e: Exception) {
            Log.e("YoutubeDLRace", "Failed to terminate process id=$id", e)
            false
        }
    }

    /**
     Shell command function with the only purpose of finding and terminating
     the yt-dlp process
     */
    private fun destroyChildProcesses(pid: Int): Boolean = try {
        val executionCommand = """
            kill_descendants() {
                for child in ${'$'}(cat "/proc/${'$'}1/task/${'$'}1/children" 2>/dev/null); do
                    kill_descendants "${'$'}child"
                    kill -KILL "${'$'}child" 2>/dev/null
                done
            }
            kill_descendants $pid
        """.trimIndent()
        val terminator = ProcessBuilder(
            "/system/bin/sh",
            "-c",
            executionCommand
        ).start()
        terminator.waitFor() == 0
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        Log.e("YoutubeDL", "Child termination interrupted", e)
        false
    } catch (e: Exception) {
        Log.e("YoutubeDL", "Failed to terminate descendants of $pid", e)
        false
    }

    /** This function is a convenience function around getInfo(request: YoutubeDLRequest): VideoInfo
     Use this function for the default yt-dlp request
     */
    suspend fun getInfo(url: String): VideoInfo = getCustomInfo(YoutubeDLRequest(url))

    /**
     Use this function directly if you have a custom request.
     */
    suspend fun getCustomInfo(request: YoutubeDLRequest): VideoInfo {
        request.addOption("--dump-json")
        val response = execute(request)
        return try {
            objectMapper.readValue(response.out, VideoInfo::class.java)
        } catch (e: IOException) {
            throw YoutubeDLException("Unable to parse video information: ${response.err}", e)
        } ?: throw YoutubeDLException("Failed to fetch video information")
    }

    class CanceledException : Exception()

    /**
     * Call this function to start any download, although, don't switch `redirectErrorStream` to `true` unless you want to debug,
     * since it corrupts JSON!
     */
    suspend fun execute(
        request: YoutubeDLRequest,
        processId: UUID? = null,
        redirectErrorStream: Boolean = false,
        callback: ((Float, Long, String) -> Unit)? = null
    ): YoutubeDLResponse = runInterruptible(Dispatchers.IO) {
        executeImplementation(request, processId, redirectErrorStream, callback)
    }

    private fun executeImplementation(
        request: YoutubeDLRequest,
        processId: UUID? = null,
        redirectErrorStream: Boolean = false,
        callback: ((Float, Long, String) -> Unit)? = null
    ): YoutubeDLResponse {
        assertInit()
        var entry: ProcessEntry? = null

        if (processId != null && !waitForIdRelease(processId)) {
            throw YoutubeDLException("Process ID already exists")
        }
        // disable caching unless explicitly requested
        if (!request.hasOption("--cache-dir") || request.getOption("--cache-dir") == null) {
            request.addOption("--no-cache-dir")
        }
        // To use curl_cffi and curl_impersonate you would have something like this:

        // request.addOption("--impersonate", "chrome")

        // To use QuickJS-NG as the JS solver
        val quickJsCli = File(requireNotNull(binDir), "libqjs-cli.so")
        if (quickJsCli.exists()) request.addOption("--js-runtimes", "quickjs:${quickJsCli.absolutePath}")

        val process: Process
        val exitCode: Int
        val stdout = StringBuffer()
        val stderr = StringBuffer()
        val startTime = System.currentTimeMillis()

        val arguments = request.buildCommand()
        val pidFile = processId?.let {
            File(TMPDIR, "ytdlp-$it-${UUID.randomUUID()}.pid").apply {
                FileUtils.deleteQuietly(this)
            }
        }
        val command: MutableList<String?> = ArrayList()

        if (pidFile != null) {
            val shellCommand = """
        echo ${'$'}${'$'} > "${pidFile.absolutePath}"
        exec "${'$'}@"
            """.trimIndent()
            command.addAll(
                listOf(
                    "/system/bin/sh",
                    "-c",
                    shellCommand,
                    "sh",
                    pythonPath!!.absolutePath,
                    ytdlpPath!!.absolutePath
                )
            )
        } else {
            command.addAll(
                listOf(
                    pythonPath!!.absolutePath,
                    ytdlpPath!!.absolutePath
                )
            )
        }

        command.addAll(arguments)
        val processBuilder = ProcessBuilder(command)
            .redirectErrorStream(redirectErrorStream)

        processBuilder.environment().apply {
            this["LD_LIBRARY_PATH"] = ENV_LD_LIBRARY_PATH
            this["SSL_CERT_FILE"] = ENV_SSL_CERT_FILE
            this["PATH"] = System.getenv("PATH").orEmpty() + ":" + binDir!!.absolutePath
            this["PYTHONHOME"] = ENV_PYTHONHOME
            this["HOME"] = ENV_PYTHONHOME
            this["TMPDIR"] = TMPDIR
        }

        process = try {
            processBuilder.start()
        } catch (e: IOException) {
            throw YoutubeDLException(e)
        }

        try {
            if (processId != null) {
                val newEntry = ProcessEntry(process)
                if (processes.putIfAbsent(processId, newEntry) != null) {
                    throw YoutubeDLException("Process ID already exists")
                }
                entry = newEntry
                Log.d("YoutubeDLRace", "registered id=$processId")
                pidFile?.let {
                    readPidFile(it)?.let { pid -> newEntry.pid = pid }
                    FileUtils.deleteQuietly(it)
                }
            }

            val outStream = process.inputStream
            val errStream = process.errorStream
            val stdOutProcessor = StreamProcessExtractor(stdout, outStream, callback)
            val stdErrProcessor = StreamGobbler(stderr, errStream)

            stdOutProcessor.join()
            stdErrProcessor.join()
            exitCode = process.waitFor()

            val out = stdout.toString()
            val err = stderr.toString()

            if (exitCode > 0) {
                if (entry != null && entry.cancelling) throw CanceledException()
                if (!ignoreErrors(request, out)) throw YoutubeDLException(err)
            }
            val elapsedTime = System.currentTimeMillis() - startTime

            val youtubeDLResponse = YoutubeDLResponse(command, exitCode, elapsedTime, out, err)
            return youtubeDLResponse
        } catch (e: InterruptedException) {
            // PID polling can also be interrupted: the cleanup scope starts as soon as we spawn.
            entry?.let { lingeringProcessTermination(it) } ?: process.destroy()
            throw e
        } finally {
            process.destroy()
            pidFile?.let { FileUtils.deleteQuietly(it) }
            if (processId != null && entry != null) processes.remove(processId, entry)
        }
    }

    /**
     * This is a suspend function, it fetches new versions of **yt-dlp**
     * then compares them to the exiting version, if there was
     * a diversion, the function will replace the exiting version
     * with the new **yt-dlp** version
     *
     * This function is guarded with a mutex
     */
    suspend fun updateYoutubeDL(
        appContext: Context,
        updateChannel: UpdateChannel = UpdateChannel.Nightly
    ): UpdateStatus? {
        assertInit()
        return try {
            updateMutex.withLock {
                YoutubeDLUpdater.update(appContext, updateChannel)
            }
        } catch (e: IOException) {
            throw YoutubeDLException("failed to update youtube-dl", e)
        }
    }

    /**
     * This returns something like "2026.08.30.232658", just the version number of **yt-dlp**.
     * For the stable version of **yt-dlp**, it’s a plain date like 2026.08.30.
     */
    fun versionNumber(appContext: Context?): String? = YoutubeDLUpdater.version(appContext)

    /**
     * This one returns the release title shown on GitHub. For **yt-dlp** that is usually the tag with a prefix,
     * e.g. yt-dlp 2026.08.30, and for nightlies something like **yt-dlp** nightly 2026.08.30.232658
     */
    fun versionName(appContext: Context?): String? = YoutubeDLUpdater.versionName(appContext)

    /**
     * Pick **"Done"** when updating has finished,
     * **"AlreadyUpToDate"** when the update function doesn't find a new version
     */
    enum class UpdateStatus {
        Done,
        AlreadyUpToDate
    }

    private const val GITHUB = "https://api.github.com/repos"

    /**
     * Call this class to pick out the update channel, the recommended choice is usually `Nightly`.
     */
    enum class UpdateChannel(val apiUrl: String) {
        Stable("$GITHUB/yt-dlp/yt-dlp/releases/latest"),
        Nightly("$GITHUB/yt-dlp/yt-dlp-nightly-builds/releases/latest"),
        Master("$GITHUB/yt-dlp/yt-dlp-master-builds/releases/latest")
    }

    const val baseName = "keytune-yt-dlp-android"
    private const val packagesRoot = "packages"
    private const val pythonBinName = "libpython.so"
    private const val pythonLibName = "libpython.tar.xz.so"
    private const val pythonDirName = "python"
    const val bundledEngineVersion = "2026.11.23"
    const val ytdlpDirName = "yt-dlp"
    const val ytdlpBin = "yt-dlp"
    private const val ytdlpLibVersion = "ytdlpLibVersion"
    private const val pythonLibVersion = "pythonLibVersion"
    val objectMapper = ObjectMapper()

    @Deprecated("Call methods on YoutubeDL directly", ReplaceWith("YoutubeDL"))
    fun getInstance() = this
}
