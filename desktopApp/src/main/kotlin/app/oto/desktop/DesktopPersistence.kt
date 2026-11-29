package app.oto.desktop

import app.oto.data.lyrics.LyricsSource
import app.oto.data.model.Song
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.prefs.Preferences

/** Small OS-backed store for desktop state; no Android Context is required. */
class DesktopPersistence {
    internal val preferences = Preferences.userRoot().node("oto.desktop")
    private val sourceJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun likedIds(): Set<String> = readLines(KEY_LIKED_IDS).toSet()

    fun saveLikedIds(ids: Set<String>) = writeLines(KEY_LIKED_IDS, ids.toList())

    /** Thumbed-down tracks. */
    fun dislikedIds(): Set<String> = readLines(KEY_DISLIKED_IDS).toSet()

    fun saveDislikedIds(ids: Set<String>) = writeLines(KEY_DISLIKED_IDS, ids.toList())

    /** Every lyric database, in the order they are asked. */
    fun lyricsSourceOrder(): List<String> =
        // The phone's rule for a saved order meeting a newer build: hidden sources drop out, a new
        // one slots in beside its declared neighbour.
        LyricsSource.ordered(readNames(DesktopLyricsClient.KEY_LYRICS_ORDER).mapNotNull(::lyricsSourceNamed))
            .map { it.label }

    fun saveLyricsSourceOrder(names: List<String>) =
        saveString(DesktopLyricsClient.KEY_LYRICS_ORDER, names.joinToString(","))

    /** The ticked sources. */
    fun lyricsEnabledSources(): Set<String> {
        val known = DesktopLyricsClient.sources.map { it.name }
        val stored = string(DesktopLyricsClient.KEY_LYRICS_SOURCES, UNSET)
        if (stored == UNSET) return known.toSet()
        val ticked = stored.split(',').map(String::trim).filter(String::isNotBlank).toSet()
        val offered = readNames(DesktopLyricsClient.KEY_LYRICS_SOURCES_SEEN).toSet()
        return ticked + known.filterNot { it in offered }
    }

    fun saveLyricsEnabledSources(names: Set<String>) {
        saveString(DesktopLyricsClient.KEY_LYRICS_SOURCES, names.joinToString(","))
        // Whatever was on screen when this was saved has now been offered, so a source left
        // unticked here is a decision rather than an omission.
        saveString(
            DesktopLyricsClient.KEY_LYRICS_SOURCES_SEEN,
            DesktopLyricsClient.sources.joinToString(",") { it.name },
        )
    }

    private fun readNames(key: String): List<String> =
        string(key, "").split(',').map(String::trim).filter(String::isNotBlank)

    /**
     * Distinguishes "never chosen" from "chosen to be empty", which a plain blank string cannot.
     */
    private val UNSET = "\u0000unset"

    fun history(): List<Song> = readSongs(KEY_HISTORY)

    fun saveHistory(songs: List<Song>) = writeSongs(KEY_HISTORY, songs.take(MAX_HISTORY))

    fun queue(): List<Song> = readSongs(KEY_QUEUE)

    fun saveQueue(songs: List<Song>) = writeSongs(KEY_QUEUE, songs.take(MAX_QUEUE))

    /** Tracks pinned to YouTube's own upload — see [DesktopOriginalVersion]. */
    internal fun originalVersionIds(): Set<String> = readLines(KEY_ORIGINAL_VERSIONS).toSet()

    internal fun saveOriginalVersionIds(ids: Set<String>) = writeLines(KEY_ORIGINAL_VERSIONS, ids.toList())

    fun downloads(): List<Song> = readSongs(KEY_DOWNLOADS)

    fun saveDownloads(songs: List<Song>) = writeSongs(KEY_DOWNLOADS, songs)

    fun playlists(): List<DesktopPlaylist> = readLines(KEY_PLAYLISTS).mapNotNull(::decodePlaylist)

    fun savePlaylists(playlists: List<DesktopPlaylist>) = writeLines(KEY_PLAYLISTS, playlists.map(DesktopPlaylist::toPreferenceLine))

    /**
     * Clears what removed features left in the settings store — Automix, Volume boost and module
     * sources — so a
     * stale value can never come back to life and nothing unused lingers.
     */
    fun forgetRetiredSettings() {
        RETIRED_KEYS.forEach { key -> runCatching { preferences.remove(key) } }
        runCatching { DesktopPreferenceChunks.remove(preferences, KEY_MODULE_INDEX_URL) }
    }

    fun boolean(key: String, default: Boolean): Boolean = preferences.getBoolean(key, default)

    fun saveBoolean(key: String, value: Boolean) = preferences.putBoolean(key, value)

    fun int(key: String, default: Int): Int = preferences.getInt(key, default)

    fun saveInt(key: String, value: Int) = preferences.putInt(key, value)

    fun float(key: String, default: Float): Float = preferences.getFloat(key, default)

    fun saveFloat(key: String, value: Float) = preferences.putFloat(key, value)

    // JioSaavn starts off: its title-and-artist matches stood in for the YouTube track the listener
    // picked, and a wrong match is a different song playing under the chosen one's name.
    fun sourceEnabled(sourceId: String): Boolean =
        boolean("source_${sourceId}_enabled", sourceId != "jiosaavn")

    fun saveSourceEnabled(sourceId: String, enabled: Boolean) =
        saveBoolean("source_${sourceId}_enabled", enabled)

    /** The source list is the desktop equivalent of Android's encrypted SourceRegistry state. */
    internal fun sourceConfigs(): List<DesktopSourceConfig> {
        val protected = DesktopPreferenceChunks.read(preferences, KEY_SOURCE_CONFIGS_PROTECTED)
        val legacy = DesktopPreferenceChunks.read(preferences, KEY_SOURCE_CONFIGS)
        val raw = if (protected != null) {
            runCatching { Base64.getDecoder().decode(protected) }.getOrNull()
                ?.let(DesktopWindowsCrypto::unprotect)
                ?.toString(StandardCharsets.UTF_8)
        } else {
            legacy
        }
        // JavaScript module sources are gone; any an older version stored are dropped here rather
        // than failing the whole list on a kind this build no longer has.
        var droppedModules = false
        val stored = raw?.let {
            runCatching {
                val entries = sourceJson.parseToJsonElement(it).jsonArray
                val kept = entries.filterNot { entry ->
                    (entry as? JsonObject)?.get("kind")?.jsonPrimitive?.contentOrNull in RETIRED_SOURCE_KINDS
                }
                droppedModules = kept.size != entries.size
                sourceJson.decodeFromJsonElement<List<DesktopSourceConfig>>(JsonArray(kept))
            }.getOrNull()
        }
        if (droppedModules) DesktopTrackLog.log("sources: removed module sources this version no longer supports")
        // Something is stored and could not be read.
        if ((raw != null || protected != null) && stored == null) {
            DesktopTrackLog.log("stored sources could not be read; leaving them untouched")
            return listOf(
                DesktopSourceConfig("jiosaavn", DesktopSourceKind.JIOSAAVN, enabled = sourceEnabled("jiosaavn")),
                DesktopSourceConfig("youtube", DesktopSourceKind.YOUTUBE),
            )
        }
        val initial = stored.orEmpty()
        val withBuiltIns = initial.toMutableList().apply {
            if (none { it.kind == DesktopSourceKind.JIOSAAVN }) {
                add(
                    DesktopSourceConfig(
                        "jiosaavn",
                        DesktopSourceKind.JIOSAAVN,
                        enabled = sourceEnabled("jiosaavn"),
                    ),
                )
            }
            if (none { it.kind == DesktopSourceKind.YOUTUBE }) {
                add(DesktopSourceConfig("youtube", DesktopSourceKind.YOUTUBE))
            }
        }

        // YouTube remains the non-removable catalogue fallback, matching the Android source
        // registry.
        // Once, for installs that had JioSaavn on from the old default: switch it off. The
        // listener can turn it back on in Settings, and that choice is then left alone.
        val jioMigrated = boolean(KEY_JIOSAAVN_DEFAULT_OFF, false)
        if (!jioMigrated) {
            saveBoolean(KEY_JIOSAAVN_DEFAULT_OFF, true)
            saveSourceEnabled("jiosaavn", false)
        }
        val normalized = withBuiltIns.map {
            when {
                it.kind == DesktopSourceKind.YOUTUBE && !it.enabled -> it.copy(enabled = true)
                it.kind == DesktopSourceKind.JIOSAAVN && !jioMigrated -> it.copy(enabled = false)
                else -> it
            }
        }.inSourceOrder()
        if (stored == null || droppedModules || normalized != stored || (DesktopPlatform.isWindows && protected == null)) {
            saveSourceConfigs(normalized)
        }
        return normalized
    }

    internal fun saveSourceConfigs(configs: List<DesktopSourceConfig>) {
        val normalized = configs.map { config ->
            if (config.kind == DesktopSourceKind.ADDON) {
                config.copy(baseUrl = DesktopAddonClient.normalizeBase(config.baseUrl))
            } else {
                config
            }
        }
        val raw = sourceJson.encodeToString(normalized)
        if (DesktopPlatform.isWindows) {
            val sealed = DesktopWindowsCrypto.protect(raw.toByteArray(StandardCharsets.UTF_8))
                ?: error("Windows could not protect the configured source credentials")
            DesktopPreferenceChunks.write(
                preferences,
                KEY_SOURCE_CONFIGS_PROTECTED,
                Base64.getEncoder().encodeToString(sealed),
            )
            DesktopPreferenceChunks.remove(preferences, KEY_SOURCE_CONFIGS)
        } else {
            DesktopPreferenceChunks.write(preferences, KEY_SOURCE_CONFIGS, raw)
        }
    }

    /** The stream ceiling in force. */
    internal fun audioQuality(): DesktopAudioQuality =
        DesktopAudioQuality.stored(
            preferences.get(KEY_AUDIO_QUALITY, null),
            hasFourRungs = preferences.getBoolean(KEY_AUDIO_QUALITY_RUNGS, false),
        )

    internal fun saveAudioQuality(value: DesktopAudioQuality) {
        preferences.put(KEY_AUDIO_QUALITY, value.name)
        preferences.putBoolean(KEY_AUDIO_QUALITY_RUNGS, true)
        runCatching { preferences.flush() }
    }

    fun string(key: String, default: String = ""): String =
        DesktopPreferenceChunks.read(preferences, key) ?: default

    fun saveString(key: String, value: String) =
        DesktopPreferenceChunks.write(preferences, key, value)

    private fun readSongs(key: String): List<Song> = readLines(key).mapNotNull(::decodeSong)

    private fun writeSongs(key: String, songs: List<Song>) =
        writeLines(key, songs.map(::encodeSong))

    private fun readLines(key: String): List<String> =
        DesktopPreferenceChunks.read(preferences, key).orEmpty()
            .split('\n')
            .filter(String::isNotBlank)

    private fun writeLines(key: String, lines: List<String>) =
        DesktopPreferenceChunks.write(preferences, key, lines.joinToString("\n"))

    private fun encodeSong(song: Song): String = listOf(
        song.videoId,
        song.title,
        song.artist,
        song.thumbnailUrl.orEmpty(),
        song.durationText.orEmpty(),
        song.artistId.orEmpty(),
        song.albumId.orEmpty(),
        song.albumName.orEmpty(),
        song.localUri.orEmpty(),
        song.localPath.orEmpty(),
        song.isVideo.toString(),
        song.isVideoOrigin.toString(),
        song.setVideoId.orEmpty(),
        song.fromAutoplay.toString(),
        song.localDateAddedSeconds?.toString().orEmpty(),
        song.localDateModifiedSeconds?.toString().orEmpty(),
        song.sourceQuality.orEmpty(),
        song.isExplicit?.toString().orEmpty(),
    ).joinToString(DELIMITER, transform = ::encode)

    private fun decodeSong(value: String): Song? {
        val fields = value.split(DELIMITER).map(::decode)
        if (fields.size < 10 || fields[0].isBlank()) return null
        val isVideo = fields.getOrNull(10)?.toBooleanStrictOrNull() ?: false
        return Song(
            videoId = fields[0],
            title = fields[1],
            artist = fields[2],
            thumbnailUrl = fields[3].ifBlank { null },
            durationText = fields[4].ifBlank { null },
            artistId = fields[5].ifBlank { null },
            albumId = fields[6].ifBlank { null },
            albumName = fields[7].ifBlank { null },
            localUri = fields[8].ifBlank { null },
            localPath = fields[9].ifBlank { null },
            isVideo = isVideo,
            isVideoOrigin = fields.getOrNull(11)?.toBooleanStrictOrNull() ?: isVideo,
            setVideoId = fields.getOrNull(12)?.ifBlank { null },
            fromAutoplay = fields.getOrNull(13)?.toBooleanStrictOrNull() ?: false,
            localDateAddedSeconds = fields.getOrNull(14)?.toLongOrNull(),
            localDateModifiedSeconds = fields.getOrNull(15)?.toLongOrNull(),
            sourceQuality = fields.getOrNull(16)?.ifBlank { null },
            isExplicit = fields.getOrNull(17)?.toBooleanStrictOrNull(),
        )
    }

    private fun decodePlaylist(value: String): DesktopPlaylist? {
        val fields = value.split(PLAYLIST_DELIMITER)
        if (fields.size < 3) return null
        val id = decode(fields[0]).ifBlank { return null }
        val title = decode(fields[1]).ifBlank { return null }
        val songs = fields[2].split(SONG_DELIMITER).filter(String::isNotBlank).mapNotNull(::decodeSong)
        return DesktopPlaylist(id, title, songs)
    }

    private fun encode(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decode(value: String): String =
        runCatching { String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8) }.getOrDefault("")

    private companion object {
        const val KEY_LIKED_IDS = "liked_ids"
        const val KEY_DISLIKED_IDS = "disliked_ids"
        const val KEY_HISTORY = "history"
        const val KEY_QUEUE = "queue"
        const val KEY_DOWNLOADS = "downloads"
        const val KEY_PLAYLISTS = "playlists"
        const val KEY_MODULE_INDEX_URL = "module_index_url"
        private const val KEY_ORIGINAL_VERSIONS = "original_versions"
        private const val KEY_AUDIO_QUALITY = "audio_quality"
        private const val KEY_AUDIO_QUALITY_RUNGS = "audio_quality_rungs"
        const val KEY_SOURCE_CONFIGS = "source_configs"
        const val KEY_SOURCE_CONFIGS_PROTECTED = "source_configs_dpapi_v1"
        const val MAX_HISTORY = 100
        const val MAX_QUEUE = 200
        const val DELIMITER = "|"
        const val PLAYLIST_DELIMITER = "#"
        const val SONG_DELIMITER = ";"
    }
}

data class DesktopPlaylist(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val songs: List<Song> = emptyList(),
)

private fun DesktopPlaylist.toPreferenceLine(): String = listOf(
    Base64.getUrlEncoder().withoutPadding().encodeToString(id.toByteArray(StandardCharsets.UTF_8)),
    Base64.getUrlEncoder().withoutPadding().encodeToString(title.toByteArray(StandardCharsets.UTF_8)),
    songs.joinToString(";") { song ->
        listOf(
            song.videoId,
            song.title,
            song.artist,
            song.thumbnailUrl.orEmpty(),
            song.durationText.orEmpty(),
            song.artistId.orEmpty(),
            song.albumId.orEmpty(),
            song.albumName.orEmpty(),
            song.localUri.orEmpty(),
            song.localPath.orEmpty(),
            song.isVideo.toString(),
            song.isVideoOrigin.toString(),
            song.setVideoId.orEmpty(),
            song.fromAutoplay.toString(),
            song.localDateAddedSeconds?.toString().orEmpty(),
            song.localDateModifiedSeconds?.toString().orEmpty(),
            song.sourceQuality.orEmpty(),
            song.isExplicit?.toString().orEmpty(),
        ).joinToString("|", transform = { field ->
            Base64.getUrlEncoder().withoutPadding().encodeToString(field.toByteArray(StandardCharsets.UTF_8))
        })
    },
).joinToString("#")

private const val KEY_JIOSAAVN_DEFAULT_OFF = "jiosaavn_default_off"

/** Settings of features Oto no longer has; see [DesktopPersistence.forgetRetiredSettings]. */
private val RETIRED_KEYS = listOf(
    "automix",
    "automix_on_skip",
    "automix_phrase_bars",
    "automix_performance",
    "volume_boost",
    "volume_boost_tone",
    "source_module_enabled",
)

/** Source kinds older versions stored that this one no longer has: JavaScript module indexes. */
private val RETIRED_SOURCE_KINDS = setOf("MODULE", "CUSTOM_MODULE")
