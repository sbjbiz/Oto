package app.oto.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration

/** A release on GitHub newer than the running copy. */
internal data class DesktopRelease(
    /** "1.1", without the tag's "v". */
    val version: String,
    val pageUrl: String,
    /** The installer, when the release carries one. */
    val setupUrl: String?,
    val setupBytes: Long,
    /** "sha256:…" as GitHub reports it, when it does. */
    val setupDigest: String?,
)

internal sealed interface DesktopUpdateState {
    data object None : DesktopUpdateState
    data class Available(val release: DesktopRelease) : DesktopUpdateState
    data class Downloading(val release: DesktopRelease, val fraction: Float) : DesktopUpdateState
    data class Installing(val release: DesktopRelease) : DesktopUpdateState
    data class Failed(val release: DesktopRelease, val reason: String) : DesktopUpdateState
}

/**
 * Asks the repo's releases on GitHub, once per launch, whether a newer Oto is out, and installs it
 * when asked: the installer upgrades this copy in place, so settings and the library stay.
 */
internal object DesktopUpdates {
    private const val REPO = "sbjbiz/Oto"
    private const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val SETUP_ASSET = "Oto-setup-x64.exe"

    /** Dropped into the portable zip by the build; that copy can't install itself. */
    private const val PORTABLE_MARKER = "Oto-portable.txt"
    private const val CHECK_DELAY_MS = 6_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val http: HttpClient by lazy {
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build()
    }

    private val _state = MutableStateFlow<DesktopUpdateState>(DesktopUpdateState.None)
    val state: StateFlow<DesktopUpdateState> = _state.asStateFlow()

    /** Hidden until the next launch; set by the banner's close button. */
    val dismissed = MutableStateFlow(false)

    /** Ends Oto the way the tray's Quit does, so the installer can replace its files. */
    @Volatile
    var quitApp: () -> Unit = { kotlin.system.exitProcess(0) }

    val currentVersion: String get() = System.getProperty("oto.version") ?: "1.0"

    /** Oto.exe when running from an installed or unzipped copy; null when run from the build. */
    private val appExe: File?
        get() = System.getProperty("jpackage.app-path")?.let(::File)?.takeIf { it.isFile }

    /** Whether Update can install, rather than only open the release page. */
    val canInstall: Boolean
        get() {
            val exe = appExe ?: return false
            return !File(exe.parentFile, PORTABLE_MARKER).exists()
        }

    private var started = false

    /** Called once at launch. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            delay(CHECK_DELAY_MS)
            val latest = runCatching { fetchLatest() }
                .onFailure { DesktopTrackLog.log("update check failed: ${it.message}") }
                .getOrNull() ?: return@launch
            if (isNewer(latest.version, currentVersion)) {
                DesktopTrackLog.log("update: Oto ${latest.version} is out (running $currentVersion)")
                _state.value = DesktopUpdateState.Available(latest)
            } else {
                DesktopTrackLog.log("update: up to date ($currentVersion, latest ${latest.version})")
            }
        }
    }

    /** The newest published release. */
    internal fun fetchLatest(): DesktopRelease {
        val request = HttpRequest.newBuilder(URI(LATEST))
            .timeout(Duration.ofSeconds(15))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Oto/$currentVersion")
            .GET()
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "GitHub answered ${response.statusCode()}" }
        return parseRelease(response.body())
    }

    internal fun parseRelease(body: String): DesktopRelease {
        val obj = json.parseToJsonElement(body) as JsonObject
        val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull ?: error("release has no tag")
        val page = obj["html_url"]?.jsonPrimitive?.contentOrNull ?: "https://github.com/$REPO/releases/latest"
        val setup = (obj["assets"] as? JsonArray)?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull == SETUP_ASSET }
        return DesktopRelease(
            version = tag.trim().removePrefix("v").removePrefix("V"),
            pageUrl = page,
            setupUrl = setup?.get("browser_download_url")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("https://github.com/") },
            setupBytes = setup?.get("size")?.jsonPrimitive?.longOrNull ?: 0L,
            setupDigest = setup?.get("digest")?.jsonPrimitive?.contentOrNull,
        )
    }

    /** Whether [candidate] ("1.2") is a later version than [current] ("1.1", "1.1.45"). */
    internal fun isNewer(candidate: String, current: String): Boolean {
        val a = numbers(candidate) ?: return false
        val b = numbers(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun numbers(version: String): List<Int>? {
        val core = version.trim().removePrefix("v").removePrefix("V")
        if (core.isEmpty()) return null
        return core.split('.').map { it.toIntOrNull() ?: return null }
    }

    /** The banner's Update: install in place, or open the page when this copy can't. */
    fun update() {
        val release = when (val now = _state.value) {
            is DesktopUpdateState.Available -> now.release
            is DesktopUpdateState.Failed -> now.release
            else -> return
        }
        if (!canInstall || release.setupUrl == null) {
            openPage(release.pageUrl)
            return
        }
        scope.launch {
            runCatching { install(release) }.onFailure {
                DesktopTrackLog.log("update to ${release.version} failed: ${it.message}")
                _state.value = DesktopUpdateState.Failed(release, it.message ?: "download failed")
            }
        }
    }

    private fun install(release: DesktopRelease) {
        val url = release.setupUrl ?: error("no installer in this release")
        val exe = appExe ?: error("not an installed copy")
        _state.value = DesktopUpdateState.Downloading(release, 0f)
        val dir = Path.of(System.getProperty("java.io.tmpdir"), "Oto-update")
        Files.createDirectories(dir)
        val setup = dir.resolve("Oto-setup-${release.version}.exe")
        val part = dir.resolve("Oto-setup-${release.version}.part")

        val response = http.send(
            HttpRequest.newBuilder(URI(url))
                .timeout(Duration.ofMinutes(10))
                .header("User-Agent", "Oto/$currentVersion")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofInputStream(),
        )
        check(response.statusCode() == 200) { "download answered ${response.statusCode()}" }
        val total = response.headers().firstValueAsLong("Content-Length").orElse(release.setupBytes)
        val digest = MessageDigest.getInstance("SHA-256")
        response.body().use { input ->
            Files.newOutputStream(part).use { output ->
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                var shown = -1
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    done += read
                    if (total > 0) {
                        val percent = (done * 100 / total).toInt()
                        if (percent != shown) {
                            shown = percent
                            _state.value = DesktopUpdateState.Downloading(release, done.toFloat() / total)
                        }
                    }
                }
            }
        }
        if (release.setupBytes > 0) {
            check(Files.size(part) == release.setupBytes) { "the download was cut short" }
        }
        release.setupDigest?.takeIf { it.startsWith("sha256:") }?.let { expected ->
            val actual = "sha256:" + digest.digest().joinToString("") { "%02x".format(it) }
            check(actual.equals(expected, ignoreCase = true)) { "the download didn't match the release" }
        }
        Files.move(part, setup, StandardCopyOption.REPLACE_EXISTING)
        _state.value = DesktopUpdateState.Installing(release)
        DesktopTrackLog.log("update: installing ${release.version} from $setup")

        // Waits for this process to end so no file is in use, runs the installer, then opens the
        // new Oto. Cancelling the installer opens the old one again.
        fun quoted(path: String) = "'" + path.replace("'", "''") + "'"
        val script = "Wait-Process -Id ${ProcessHandle.current().pid()} -ErrorAction SilentlyContinue; " +
            "Start-Process -FilePath ${quoted(setup.toString())} -Wait; " +
            "Start-Process -FilePath ${quoted(exe.path)}"
        ProcessBuilder(
            "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden",
            "-Command", script,
        ).start()
        Thread.sleep(800)
        quitApp()
    }

    /** The release's page on GitHub, for when installing from inside Oto didn't work. */
    fun openReleasePage() {
        val release = when (val now = _state.value) {
            is DesktopUpdateState.Available -> now.release
            is DesktopUpdateState.Failed -> now.release
            is DesktopUpdateState.Downloading -> now.release
            is DesktopUpdateState.Installing -> now.release
            DesktopUpdateState.None -> return
        }
        openPage(release.pageUrl)
    }

    private fun openPage(url: String) {
        runCatching { java.awt.Desktop.getDesktop().browse(URI(url)) }
            .recoverCatching { ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start() }
            .onFailure { DesktopTrackLog.log("couldn't open $url: ${it.message}") }
    }
}
