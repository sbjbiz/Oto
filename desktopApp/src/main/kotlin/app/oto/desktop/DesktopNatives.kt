package app.oto.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Unpacks Oto's own native libraries out of the jar and loads them. */
internal object DesktopNatives {

    /** Where unpacked libraries live, alongside the desktop log. */
    private val home: Path by lazy { Path.of(otoDataDir(), "native") }

    /**
     * Removes what earlier versions left beside the log for Automix — its libraries, its two
     * models and every cached analysis — which nothing reads any more.
     */
    fun removeLeftovers() {
        runCatching {
            val old = Path.of(otoDataDir(), "analysis").toFile()
            if (old.exists() && old.deleteRecursively()) DesktopTrackLog.log("removed the old Automix data folder")
        }
    }

    /**
     * Loads FFmpeg's libraries in the background, ahead of the first song, and says in the log
     * what loaded — so a build missing one of them shows at startup rather than at the first play.
     */
    fun warmUpFfmpeg() {
        Thread({
            runCatching {
                val format = org.bytedeco.ffmpeg.global.avformat.avformat_version()
                val codec = org.bytedeco.ffmpeg.global.avcodec.avcodec_version()
                val scale = org.bytedeco.ffmpeg.global.swscale.swscale_version()
                val resample = org.bytedeco.ffmpeg.global.swresample.swresample_version()
                DesktopTrackLog.log(
                    "ffmpeg ready: avformat ${version(format)} · avcodec ${version(codec)} · " +
                        "swscale ${version(scale)} · swresample ${version(resample)}",
                )
            }.onFailure { DesktopTrackLog.log("ffmpeg failed to load: $it") }
        }, "Oto-FFmpeg-Load").apply {
            isDaemon = true
            start()
        }
    }

    private fun version(packed: Int): String = "${packed ushr 16}.${(packed ushr 8) and 0xFF}.${packed and 0xFF}"

    /** Unpacks and loads a native library that travels in the jar. */
    fun loadNative(name: String) {
        val fileName = System.mapLibraryName(name)
        System.load(unpack("/native/$fileName", fileName).toString())
    }

    /**
     * Copies a classpath resource to [name] under [home], skipping the copy when the file already
     * there is the same size and no older than the resource.
     *
     * Size alone is not enough: a rebuilt library can come out byte-for-byte the same length as the
     * one it replaces, and the stale copy was then loaded forever — a native fix that never ran.
     */
    private fun unpack(resource: String, name: String): Path {
        Files.createDirectories(home)
        val target = home.resolve(name)
        val stream = javaClass.getResourceAsStream(resource)
            ?: error("$resource is missing from this build")
        stream.use { input ->
            val connection = javaClass.getResource(resource)?.openConnection()
            val expected = connection?.contentLengthLong ?: -1L
            val builtAt = connection?.lastModified ?: 0L
            if (Files.exists(target) && expected > 0 && Files.size(target) == expected &&
                Files.getLastModifiedTime(target).toMillis() >= builtAt
            ) {
                return target
            }
            val partial = home.resolve("$name.partial")
            Files.copy(input, partial, StandardCopyOption.REPLACE_EXISTING)
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    }
}
