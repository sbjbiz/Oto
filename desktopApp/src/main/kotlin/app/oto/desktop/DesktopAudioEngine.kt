package app.oto.desktop

import app.oto.data.innertube.StreamResolver

import app.oto.data.model.Song
import app.oto.playback.EqCurve
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

class DesktopPlaybackEngine(
    private val onEnded: () -> Unit,
    private val onCrossfaded: (Song) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DesktopPlaybackState())
    val state: StateFlow<DesktopPlaybackState> = _state.asStateFlow()

    private val sink = DesktopAudioSink()
    private val commands = ConcurrentLinkedQueue<Command>()
    private val running = AtomicBoolean(true)

    // The output sheet changes the persisted mixer directly. Observe that single source of truth
    // here so both the shared main-player sheet and the desktop settings dialog move the live
    // stream, on Windows and Linux alike.
    private var observedOutputDevice = DesktopAudioDevices.selected.value
    private val outputDeviceJob = scope.launch {
        DesktopAudioDevices.selected.collect { selected ->
            if (selected != observedOutputDevice) {
                observedOutputDevice = selected
                commands += Command.Reconfigure
            }
        }
    }

    init {
        // Windows' endpoint watcher bumps this signal from the OS's own push.
        scope.launch {
            DesktopAudioDevices.changes.collect {
                if (DesktopPlatform.isWindows) return@collect // its native side moves the stream itself
                observedOutputDevice.let { chosen ->
                    if (chosen != DesktopAudioDevices.SYSTEM_DEFAULT &&
                        DesktopAudioDevices.mixerFor(chosen) == null
                    ) {
                        // The stored device is gone: fall back to the system default rather than
                        // leaving playback pointed at a mixer that no longer exists.
                        DesktopAudioDevices.select(DesktopAudioDevices.SYSTEM_DEFAULT)
                        observedOutputDevice = DesktopAudioDevices.SYSTEM_DEFAULT
                        commands += Command.Reconfigure
                    }
                }
            }
        }
    }

    private var resolveJob: Job? = null
    private var upgradeJob: Job? = null
    private var nextResolveJob: Job? = null

    @Volatile private var playbackSpeed = 1f
    @Volatile private var volume = 1f
    @Volatile private var paused = true
    // Volatile, every one of them: these are set from the UI thread when a setting changes and read
    // from the audio thread on the next block.
    @Volatile private var audioQuality = "HIGH"
    @Volatile private var crossfadeSeconds = 0
    @Volatile private var nextSong: Song? = null

    /**
     * A [nextSong] an addon may serve, not yet resolved: it is held until the transition into it
     * is close, then armed by [armAddonUpcoming].
     */
    private val awaitingArm = java.util.concurrent.atomic.AtomicReference<Song?>(null)
    private var retryingSongId: String? = null

    /** Owned by the audio thread once handed over; never touched from outside. */
    private class Track(
        val song: Song,
        val decoder: DesktopDecodeAhead,
        val stream: DesktopStream,
        /** Where in this track its first rendered sample sits; moved when an upgrade reopens it. */
        var startUs: Long,
    ) {
        var finished = false

        /**
         * The incoming deck's buffer during a crossfade, so each mix block gets exactly the
         * samples it asks for; drained by [readCurrent] once the track is promoted.
         */
        var buffer: DesktopTempoBuffer? = null

        /** Brings this track to the output stream's rate, when the two differ; see [readSource]. */
        var converter: DesktopRateConverter? = null

        /** Back to reading the decoder directly, after anything moved it. */
        fun dropBuffer() {
            // The converter's history is from before whatever moved the decoder.
            converter = null
            buffer = null
        }
    }

    private sealed interface Command {
        class Start(val track: Track, val playWhenReady: Boolean) : Command
        /** Replaces only the playing deck; a quality upgrade must not discard the prepared next deck. */
        class ReplaceCurrent(val track: Track, val playWhenReady: Boolean) : Command
        class Upcoming(val track: Track) : Command
        /** A better copy of the incoming track, found after it was opened; see [upgradeIncoming]. */
        class ReplaceUpcoming(val track: Track) : Command
        class SeekTo(val millis: Long) : Command
        data object ClearUpcoming : Command
        data object Reconfigure : Command
        data object Flush : Command
    }

    private val thread = Thread(::pump, "Oto-Audio").apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY + 2
        start()
    }

    // ---- the surface the application uses -------------------------------

    fun load(song: Song, playWhenReady: Boolean = true, startAtMs: Long = 0L) {
        retryingSongId = null
        resumes = 0
        loadInternal(
            song,
            playWhenReady,
            excludedSourceId = refusedSources[song.videoId],
            startAtMs = startAtMs.coerceAtLeast(0L),
        )
    }

    /**
     * Sources that handed over a URL they could not actually serve, by track.
     *
     * Remembered for the session, not just for the retry: without it every play of the same track
     * asks the same dead source again and waits for it to fail before falling back.
     */
    private val refusedSources = ConcurrentHashMap<String, String>()

    private fun loadInternal(
        song: Song,
        playWhenReady: Boolean,
        excludedSourceId: String? = null,
        startAtMs: Long = 0L,
        /** Why the first attempt failed, when this call is the retry. */
        priorFailure: Throwable? = null,
    ) {
        resolveJob?.cancel()
        nextResolveJob?.cancel()
        upgradeJob?.cancel()
        commands += Command.Flush
        searchingBetterFor = null
        incomingSearchingFor = null
        _state.value = DesktopPlaybackState(song = song, volume = volume, isLoading = true)
        resolveJob = scope.launch {
            // Only when the file is really there: a download record can outlive the file it names,
            // and handing the decoder a path that is not there fails as "could not open stream"
            // with nothing to say why. A missing one falls through to the sources instead.
            // The plain path, not a file:// URI. FFmpeg does not percent-decode what it is given,
            // so a URI for "Justin Bieber - Peaches (feat. …).m4a" sent it looking for a file
            // literally named "Justin%20Bieber%20-%20…" and it answered ENOENT for a file that was
            // sitting right there.
            val localUrl = DesktopDownloadManager.savedFile(song)?.toAbsolutePath()?.toString()
            val resolved = localUrl?.let { Result.success(DesktopLiveResolution(DesktopStream(it))) }
                ?: DesktopMusicSources.resolveLive(song, audioQuality, excludedSourceId)
            resolved.fold(
                onSuccess = { live ->
                    val opened = openTrack(song, live.stream, startAtMs)
                    opened.fold(
                        onSuccess = { track ->
                            searchingBetterFor = song.videoId.takeIf { live.pendingSubstitute != null }
                            commands += Command.Start(track, playWhenReady)
                            live.pendingSubstitute?.let { watchForUpgrade(song, it) }
                        },
                        onFailure = { failure -> retryAfterFailure(song, playWhenReady, live.stream, failure) },
                    )
                },
                onFailure = { failure ->
                    val reported = priorFailure ?: failure
                    _state.value = DesktopPlaybackState(
                        song = song,
                        volume = volume,
                        error = reported.message ?: "Playback failed",
                    )
                },
            )
        }
    }

    /** Opens a decoder on [stream], off the audio thread. */
    private suspend fun openTrack(song: Song, stream: DesktopStream, startAtMs: Long): Result<Track> =
        withContext(Dispatchers.IO) {
            val decoder = DesktopAudioDecoder()
            decoder.open(
                url = stream.url,
                headers = stream.headers,
                // Float throughout: the processors work in it and the sink converts once, at the
                // end.
                requested = DesktopPcmFormat(44_100, 2, bytesPerSample = 4, isFloat = true),
                windowed = stream.windowedReads,
                transport = stream.transport,
            ).map {
                if (startAtMs > 0) decoder.seek(startAtMs * 1_000)
                // From here the decoder belongs to its own read-ahead thread: the audio thread only
                // ever takes what has already been decoded, so a slow network read is not a gap.
                val ahead = DesktopDecodeAhead(
                    source = decoder,
                    outputFormat = decoder.outputFormat,
                    durationUs = decoder.durationUs,
                    measuredFormat = decoder.measuredFormat,
                    name = "Oto-Decode ${song.title.take(24)}",
                )
                Track(song, ahead, stream, startAtMs * 1_000)
            }.onFailure { decoder.close() }
        }

    /**
     * A source that cannot actually be decoded is struck off and the track asked for again, once.
     */
    private fun retryAfterFailure(song: Song, playWhenReady: Boolean, stream: DesktopStream, failure: Throwable) {
        if (retryingSongId != song.videoId) {
            retryingSongId = song.videoId
            DesktopTrackLog.log("could not decode '${song.title}' from ${DesktopMusicSources.sourceNameFor(stream)}: ${failure.message}")
            if (stream.sourceId == YOUTUBE_SOURCE_ID) {
                // YouTube is the one source every track has, so it is never struck off: striking
                // it off was how a song that played earlier came back as "can't play" for the rest
                // of the session, and how one network blip left every track skipping. Its URL
                // simply goes stale — so the retry asks for a fresh one instead.
                StreamResolver.forgetUrl(song.videoId)
                loadInternal(song, playWhenReady, priorFailure = failure)
            } else {
                stream.sourceId?.let { refusedSources[song.videoId] = it }
                loadInternal(song, playWhenReady, excludedSourceId = stream.sourceId, priorFailure = failure)
            }
        } else {
            _state.value = DesktopPlaybackState(
                song = song,
                volume = volume,
                error = "Could not play this track: ${failure.message}",
            )
        }
    }

    /**
     * The second look: a track that started on YouTube because the other sources were still
     * searching gets swapped once one of them answers.
     */
    private fun watchForUpgrade(song: Song, pending: Deferred<DesktopStream?>) {
        upgradeJob = scope.launch {
            try {
                if (take(song, runCatching { pending.await() }.getOrNull())) return@launch
                // The live race takes the first copy that beats YouTube, so a slower lossless
                // source can still be searching when a lossy one wins — and a source that failed
                // that minute may answer properly now. Android asks again; so does this.
                repeat(LOSSLESS_FOLLOW_UPS) {
                    val current = _state.value
                    if (current.song?.videoId != song.videoId) return@launch
                    if (current.streamFormat?.isLossless == true) return@launch
                    if (current.streamFormat?.isDolbyAtmos == true) return@launch
                    if (DesktopMusicSources.ceiling(null) != DesktopAudioQuality.LOSSLESS) return@launch
                    val playing = DesktopStream(url = "", format = current.streamFormat ?: DesktopStreamFormat(), sourceId = current.streamSourceId)
                    if (take(song, DesktopMusicSources.upgradeFor(song, playing))) return@launch
                }
                DesktopTrackLog.log("no better copy of '${song.title}' was found")
            } finally {
                // Settled either way: the badge stops saying "upgrading" the moment the search
                // stops, never on a timer.
                // Only this song's: by now the queue may have blended on to another whose own
                // search is still running.
                if (searchingBetterFor == song.videoId) searchingBetterFor = null
                _state.update { if (it.song?.videoId == song.videoId) it.copy(searchingBetter = false) else it }
            }
        }
    }

    /** Swaps [better] in when it is worth the break, and says whether the question is settled. */
    private suspend fun take(song: Song, better: DesktopStream?): Boolean {
        if (better == null) return false
        val current = _state.value
        if (current.song?.videoId != song.videoId) return true
        if (!DesktopMusicSources.worthSwapping(better.format, current.streamFormat)) {
            DesktopTrackLog.log(
                "keeping '${song.title}' on what is playing — " +
                    "${DesktopMusicSources.sourceNameFor(better)} offered nothing better",
            )
            return false
        }
        DesktopTrackLog.log(
            "upgrading '${song.title}' to ${better.format.summary.ifBlank { "another rendition" }}" +
                " from ${DesktopMusicSources.sourceNameFor(better)}",
        )
        swapStream(song, better, current.positionMs)
        return true
    }

    /** Re-opens the current track on a different stream, carrying the playhead over. */
    private fun swapStream(song: Song, stream: DesktopStream, positionMs: Long) {
        scope.launch {
            openTrack(song, stream, positionMs).fold(
                onSuccess = { track ->
                    val latest = _state.value
                    if (latest.song?.videoId != song.videoId) {
                        track.decoder.close()
                        return@fold
                    }
                    // Resolving and opening the better rendition can take a few seconds. Hand it
                    // over at the live playhead rather than jumping back to the position at which
                    // the upgrade was first offered.
                    if (kotlin.math.abs(latest.positionMs - positionMs) >= UPGRADE_RESEEK_THRESHOLD_MS) {
                        track.decoder.seek(latest.positionMs * 1_000)
                        track.startUs = latest.positionMs * 1_000
                    }
                    commands += Command.ReplaceCurrent(track, playWhenReady = latest.isPlaying)
                },
                onFailure = { failure ->
                    DesktopTrackLog.log(
                        "could not open the copy of '${song.title}' from " +
                            "${DesktopMusicSources.sourceNameFor(stream)}: ${failure.message}",
                    )
                    _state.update { it.copy(
                        error = "Could not switch version: ${failure.message ?: "that copy would not open"}",
                    ) }
                },
            )
        }
    }

    /** Re-opens the current track, keeping the playhead. */
    fun reloadCurrent(forceSourceRefresh: Boolean = false) {
        val current = _state.value
        val song = current.song ?: return
        if (forceSourceRefresh) DesktopAddonSource.clearCompletedTrackCalls()
        upgradeJob?.cancel()
        DesktopTrackLog.log(
            "re-opening '${song.title}' — pinned to the original: " +
                "${DesktopOriginalVersion.isPinned(song.videoId)}",
        )
        scope.launch {
            DesktopMusicSources.resolve(song, audioQuality).fold(
                onSuccess = { stream ->
                    if (_state.value.song?.videoId != song.videoId) return@fold
                    DesktopTrackLog.log("re-opened from ${DesktopMusicSources.sourceNameFor(stream)}")
                    swapStream(song, stream, current.positionMs)
                },
                onFailure = { failure ->
                    DesktopTrackLog.log("could not re-open '${song.title}': ${failure.message}")
                    _state.update { it.copy(
                        error = "Could not switch version: ${failure.message ?: "no source answered"}",
                    ) }
                },
            )
        }
    }

    fun togglePlayPause() {
        if (paused) play() else pause()
    }

    fun play() {
        paused = false
        _state.update { it.copy(isPlaying = true) }
    }

    fun pause() {
        paused = true
        _state.update { it.copy(isPlaying = false) }
    }

    fun seekTo(positionMs: Long) {
        // TEMP seek diagnostics: who asked, so a seek undone by a second one shows up.
        DesktopTrackLog.log(
            "seek requested: ${positionMs}ms (at ${_state.value.positionMs}ms) from " +
                Throwable().stackTrace.drop(1).take(6).joinToString(" < ") { "${it.fileName}:${it.lineNumber}" },
        )
        commands += Command.SeekTo(positionMs.coerceAtLeast(0))
    }

    fun setPlaybackSpeed(speed: Float) {
        playbackSpeed = speed.coerceIn(0.25f, 3.0f)
    }

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        sink.gain = volume
        _state.update { it.copy(volume = volume) }
    }

    /** Sets the source quality ceiling used the next time a track is resolved. */
    fun setAudioQuality(quality: String) {
        audioQuality = quality.uppercase()
    }

    fun setCrossfadeSeconds(seconds: Int) {
        crossfadeSeconds = seconds.coerceIn(0, MAX_CROSSFADE_SECONDS)
        if (crossfadeSeconds == 0) clearUpcoming()
    }

    /** Resolves and prepares the next queue item without starting it. */
    fun prepareNext(song: Song?) {
        // Past the midpoint of a blend the player already shows the incoming song, and the app
        // answers that by asking for the track *after* it — which would clear the upcoming track
        // this blend is still playing. Held until the blend ends, and then carried out.
        synchronized(blendLock) {
            if (displaySwitched) {
                deferredNext = song
                hasDeferredNext = true
                return
            }
        }
        nextResolveJob?.cancel()
        clearUpcoming()
        if (song == null || crossfadeSeconds == 0) return
        nextSong = song
        // A download plays from its file, here as in [loadInternal] — never from whichever source
        // would have answered for it.
        val local = DesktopDownloadManager.savedFile(song)?.toAbsolutePath()?.toString()?.let { DesktopStream(it) }
        if (local == null && DesktopMusicSources.mayServeFromAddon(song)) {
            // Android does not read an addon's track ahead; it is asked for a stream only once the
            // track is about to play. Held here and armed shortly before the transition — see
            // [armAddonUpcoming].
            DesktopTrackLog.log("'${song.title}' may come from an addon, so it is not read ahead")
            awaitingArm.set(song)
            return
        }
        resolveUpcoming(song, local)
    }

    /**
     * Resolves [song] (or takes its file) and opens it as the incoming track, off the audio thread.
     *
     * [race] is for a track armed shortly before its transition: the sources ranked above YouTube
     * are raced against it, as when a track is started by hand, so the blend never waits on a slow
     * addon — an addon routinely takes 10-15s to answer, which outlasted the arming lead and left
     * the marker on the scrubber with no transition behind it. Whatever the race was still waiting
     * on is swapped in when it answers; see [upgradeIncoming].
     */
    private fun resolveUpcoming(song: Song, local: DesktopStream? = null, race: Boolean = false) {
        nextResolveJob = scope.launch {
            val askedAt = System.nanoTime()
            val resolved: Result<DesktopLiveResolution> = when {
                local != null -> Result.success(DesktopLiveResolution(local))
                race -> DesktopMusicSources.resolveLive(song, audioQuality)
                else -> DesktopMusicSources.resolve(song, audioQuality).map { DesktopLiveResolution(it) }
            }
            resolved.fold(
                onSuccess = { live ->
                    openTrack(song, live.stream, startAtMs = 0).fold(
                        onSuccess = { track ->
                            // A newer [prepareNext] may have asked for another track while this one
                            // was resolving.
                            if (nextSong?.videoId != song.videoId) {
                                track.decoder.close()
                                live.pendingSubstitute?.cancel()
                                return@fold
                            }
                            DesktopTrackLog.log(
                                "incoming '${song.title}' ready from ${DesktopMusicSources.sourceNameFor(live.stream)}" +
                                    " in ${(System.nanoTime() - askedAt) / 1_000_000}ms",
                            )
                            commands += Command.Upcoming(track)
                            live.pendingSubstitute?.let { upgradeIncoming(song, track.stream, it) }
                        },
                        onFailure = { failure ->
                            DesktopTrackLog.log("could not open incoming '${song.title}': ${failure.message}")
                            live.pendingSubstitute?.cancel()
                            if (nextSong?.videoId == song.videoId) nextSong = null
                        },
                    )
                },
                onFailure = { failure ->
                    DesktopTrackLog.log("could not resolve incoming '${song.title}': ${failure.message}")
                    if (nextSong?.videoId == song.videoId) nextSong = null
                },
            )
        }
    }

    /**
     * Swaps in the better copy a raced resolve of the incoming track was still waiting on.
     *
     * Not a child of [nextResolveJob]: the next [prepareNext] cancels that the moment the blend
     * moves the queue on, and by then this answer belongs to the track now playing.
     */
    private fun upgradeIncoming(song: Song, opened: DesktopStream, pending: Deferred<DesktopStream?>) {
        // The player says "upgrading" for this track from the moment it is shown, mid-blend.
        incomingSearchingFor = song.videoId
        scope.launch {
            val better = runCatching { pending.await() }.getOrNull()
                ?.takeIf { DesktopMusicSources.worthSwapping(it.format, opened.format) }
            if (better == null) {
                settleIncomingSearch(song)
                return@launch
            }
            // Not heard yet: the incoming deck itself is replaced, with nothing to interrupt.
            if (upcoming?.song?.videoId == song.videoId && fadeRemaining <= 0 && !displaySwitched) {
                openTrack(song, better, startAtMs = 0).fold(
                    onSuccess = { commands += Command.ReplaceUpcoming(it) },
                    onFailure = { settleIncomingSearch(song) },
                )
                return@launch
            }
            playingUpgrade(song, better)
        }
    }

    /** The incoming track's search is over without anything for the playing-track upgrade. */
    private fun settleIncomingSearch(song: Song) {
        if (incomingSearchingFor != song.videoId) return
        incomingSearchingFor = null
        _state.update { if (it.song?.videoId == song.videoId) it.copy(searchingBetter = false) else it }
    }

    /**
     * Hands a better copy of [song] to the ordinary playing-track upgrade, once the blend into it
     * has finished — [replaceCurrent] refuses anything mid-blend.
     */
    private fun playingUpgrade(song: Song, better: DesktopStream) {
        scope.launch {
            repeat(BLEND_WAIT_POLLS) {
                val playing = _state.value.song?.videoId == song.videoId
                if (playing && !displaySwitched && fadeRemaining <= 0) {
                    // Handed over: from here the search is the playing track's, and ends with it.
                    searchingBetterFor = song.videoId
                    if (incomingSearchingFor == song.videoId) incomingSearchingFor = null
                    watchForUpgrade(song, kotlinx.coroutines.CompletableDeferred(better))
                    return@launch
                }
                // Skipped past, or never reached.
                if (!playing && upcoming?.song?.videoId != song.videoId) {
                    settleIncomingSearch(song)
                    return@launch
                }
                delay(BLEND_WAIT_POLL_MS)
            }
            settleIncomingSearch(song)
        }
    }

    fun release() {
        running.set(false)
        resolveJob?.cancel()
        nextResolveJob?.cancel()
        upgradeJob?.cancel()
        thread.interrupt()
        scope.cancel()
    }

    /**
     * [release], then waits for the audio thread to close its decoders and the output stream.
     *
     * For quitting. exitProcess tears native libraries down underneath any thread still inside
     * them, and the audio thread is always inside FFmpeg or WASAPI — quitting from the tray
     * mid-song ended in a native crash rather than a clean exit.
     */
    fun shutdown(timeoutMs: Long = 2_000) {
        release()
        runCatching { thread.join(timeoutMs) }
    }

    private fun clearUpcoming() {
        nextSong = null
        awaitingArm.set(null)
        commands += Command.ClearUpcoming
    }

    // ---- the audio thread -----------------------------------------------

    private var current: Track? = null
    private var upcoming: Track? = null
    private var speedProcessor: DesktopAudioSpeed? = null
    /** One widener per side of a mix, because widening is a property of a track. */
    private var spatial: DesktopSpatialAudio? = null
    private var spatialIncoming: DesktopSpatialAudio? = null

    /** One equaliser over each side of a mix, matching Android's per-player pair. */
    private var equalizer = DesktopEqualizer()
    private var equalizerIncoming = DesktopEqualizer()
    private var silence: DesktopSilenceSkipper? = null

    /** The playing track's heard position, on the sink's played-frame count; see [play]. */
    private val playhead = DesktopPlayhead()
    private var fadeRemaining = 0
    private var fadeTotal = 0

    /**
     * Samples of the incoming track already rendered under the outgoing one.
     *
     * A blend plays the next track for the whole length of the fade before it
     * becomes the current one, so at handover it is seconds in — not at its
     * start. Android has no equivalent because it crossfades between two whole
     * players and the session simply moves onto the one already playing; here
     * there is a single sink, so what the incoming track has actually consumed
     * has to be counted to be known.
     */
    private var incomingSourceFrames = 0.0
    private var mixed = FloatArray(0)
    private var endPadding = FloatArray(0)
    private var currentReadCount = 0
    private var incomingReadCount = 0

    /**
     * Output frames handed to the sink, on the same count as [DesktopAudioSink.framesPlayed]:
     * the difference is what is queued but not yet heard. Re-synced wherever the sink drops or
     * restarts its queue.
     */
    private var framesWritten = 0L

    /**
     * Whether the player has already moved to the incoming song. Set halfway through a blend,
     * matching Android: the outgoing song stays on screen while it is the louder of the two, and
     * the incoming one takes over the moment it is. The audio carries on blending to the end.
     */
    @Volatile private var displaySwitched = false
    private val blendLock = Any()
    private var deferredNext: Song? = null
    private var hasDeferredNext = false

    private fun pump() {
        while (running.get()) {
            runCatching { step() }.onFailure { failure ->
                if (failure is InterruptedException) return
                DesktopTrackLog.log("audio thread recovered from: ${failure.message}")
            }
        }
        closeEverything()
    }

    private fun step() {
        drainCommands()
        val track = current
        if (track == null || paused) {
            if (paused) sink.pause()
            Thread.sleep(20)
            return
        }
        sink.resume()

        val block = readCurrent(track)
        val count = currentReadCount
        if (block == null) {
            if (fadeRemaining > 0 && upcoming != null) {
                val channels = sink.format.channels.coerceAtLeast(1)
                val wanted = MIX_END_PADDING_FRAMES * channels
                if (endPadding.size < wanted) endPadding = FloatArray(wanted)
                java.util.Arrays.fill(endPadding, 0, wanted, 0f)
                val (blended, blendedCount) = blend(track, endPadding, wanted)
                val (stretched, stretchedCount) = stretch(blended, blendedCount)
                play(track, stretched, stretchedCount)
                publishPosition(track)
                return
            }
            if (resumeIfCutShort(track)) return
            finishTrack(track)
            return
        }
        if (count == 0) return

        val (blended, blendedCount) = blend(track, block, count)
        val quiet = silence?.also { it.enabled = skipSilenceEnabled }
        val skippedBefore = quiet?.skippedFrames ?: 0L
        val trimmed = quiet?.process(blended, blendedCount) ?: blended
        val trimmedCount = quiet?.outputCount ?: blendedCount
        val skipped = (quiet?.skippedFrames ?: 0L) - skippedBefore
        val (stretched, stretchedCount) = stretch(trimmed, trimmedCount)
        play(track, stretched, stretchedCount, skipped)
        publishPosition(track)
    }

    /**
     * Hands a block to the sink, first telling [playhead] how it maps onto [track]: at what rate,
     * and how much silence was cut ahead of it. Recorded against the frame it starts on, so it
     * takes effect when that frame is heard rather than a queue's length early.
     */
    private fun play(track: Track, samples: FloatArray, count: Int, skippedFrames: Long = 0L) {
        val rate = sink.format.sampleRate
        if (rate > 0) {
            playhead.change(
                frame = framesWritten,
                usPerFrame = usPerFrame(),
                // Cut before the listener's stretch, so it is the track's time, not the speaker's.
                skippedUs = skippedFrames.coerceAtLeast(0L) * 1_000_000.0 / rate,
            )
        }
        sink.write(samples, count)
        framesWritten += count / sink.format.channels.coerceAtLeast(1)
        if (count > 0 && _state.value.awaitingAudio) _state.update { it.copy(awaitingAudio = false) }
    }

    /** Source time each output frame covers, at the listener's speed. */
    private fun usPerFrame(): Double =
        1_000_000.0 / sink.format.sampleRate.coerceAtLeast(1) * playbackSpeed

    /** Starts [playhead] over: what the speakers are playing right now is [positionUs]. */
    private fun resetPlayhead(positionUs: Long) {
        playhead.reset(sink.framesPlayed(), positionUs, usPerFrame())
    }

    /** Mixes the outgoing track with the one coming in, when a crossfade is running. */
    private fun blend(track: Track, block: FloatArray, count: Int): Pair<FloatArray, Int> {
        val incoming = upcoming
        // Widened first, whether or not a mix is running, then equalised.
        widen(spatial, track, block, count)
        equalise(equalizer, block, count)
        if (fadeRemaining <= 0 || incoming == null) return block to count

        if (mixed.size < count) mixed = FloatArray(count)
        val other = readIncoming(incoming, count)
        val otherCount = incomingReadCount
        incomingSourceFrames += otherCount.toDouble() / sink.format.channels.coerceAtLeast(1)
        if (other != null) {
            widen(spatialIncoming, incoming, other, otherCount)
            equalise(equalizerIncoming, other, otherCount)
        }
        val channels = sink.format.channels.coerceAtLeast(1)
        var index = 0
        while (index < count) {
            val progress = ((fadeTotal - fadeRemaining).toFloat() / fadeTotal.coerceAtLeast(1)).coerceIn(0f, 1f)
            // Equal power. The two gains sum past 1 — up to 1.41 at the midpoint — and two loud
            // masters peaking together would be clipped hard by the sink. A smooth trim of
            // 1 / sqrt(out + into) holds that to 1.19 for at most 1.5 dB, and reshapes nothing:
            // the same trim Android's two players take.
            val out = kotlin.math.sqrt(1f - progress)
            val into = kotlin.math.sqrt(progress)
            val trim = 1f / kotlin.math.sqrt((out + into).coerceAtLeast(1f))
            val stop = minOf(count, index + GAIN_STEP_FRAMES * channels)
            val span = stop - index
            while (index < stop) {
                val arriving = if (index < otherCount) other!![index] else 0f
                mixed[index] = (block[index] * out + arriving * into) * trim
                index++
            }
            fadeRemaining -= span
        }
        val progress = ((fadeTotal - fadeRemaining).toFloat() / fadeTotal.coerceAtLeast(1))
        if (!displaySwitched && progress >= DISPLAY_SWITCH_AT && fadeRemaining > 0) switchDisplay(incoming)
        if (fadeRemaining <= 0) promoteUpcoming()
        return mixed to count
    }

    /**
     * Reads the playing deck: first whatever a crossfade left in its buffer, then the decoder
     * itself once that has played out.
     */
    private fun readCurrent(track: Track): FloatArray? {
        val buffer = track.buffer
        if (buffer != null && buffer.available > 0) {
            val block = buffer.take(DEFAULT_BUFFER_OUTPUT_SAMPLES)
            currentReadCount = buffer.outputCount
            return block
        }
        track.buffer = null
        val block = readSource(track)
        currentReadCount = if (block == null) 0 else sourceReadCount
        return block
    }

    /** Supplies exactly one outgoing block of the incoming deck, retaining any stretched surplus. */
    private fun readIncoming(track: Track, wanted: Int): FloatArray? {
        // Always through a buffer. Read raw, the incoming deck gave one decoder block per outgoing
        // block whatever its size: a shorter one (Opus hands over 20ms at a time) left the rest of
        // the mix block silent, and a longer one had its end cut off — a crackle all through the
        // fade. The buffer is a plain FIFO, and once the track is promoted [readCurrent] drains it
        // and goes back to the decoder.
        val buffer = track.buffer ?: DesktopTempoBuffer(
            sink.format.channels.coerceAtLeast(1),
            sink.format.sampleRate,
        ).also { track.buffer = it }
        while (buffer.available < wanted) {
            val source = readSource(track) ?: break
            if (sourceReadCount == 0) break
            buffer.push(source, sourceReadCount)
        }
        if (buffer.available == 0) {
            incomingReadCount = 0
            return null
        }
        val block = buffer.take(wanted)
        incomingReadCount = buffer.outputCount
        return block
    }

    /** How much of the array [readSource] returned is this block. */
    private var sourceReadCount = 0

    /**
     * The next block of [track], at the output stream's rate.
     *
     * The stream is opened at the rate of the track that started it, and a decoder hands over its
     * file's own rate. Mixed in unconverted — the incoming track of every crossfade whose rate
     * differed — 48 kHz audio on a 44.1 kHz stream plays 8% slow and a semitone and a half flat,
     * and stayed that way for the rest of the track, until Next reopened the stream at its rate.
     * Android never meets it: each of its players has its own output.
     */
    private fun readSource(track: Track): FloatArray? {
        val block = track.decoder.readSamples() ?: return null
        val count = track.decoder.sampleCount
        val from = track.decoder.outputFormat.sampleRate
        val to = sink.format.sampleRate
        if (from <= 0 || to <= 0 || from == to) {
            track.converter = null
            sourceReadCount = count
            return block
        }
        val converter = track.converter?.takeIf { it.fromRate == from && it.toRate == to }
            ?: DesktopRateConverter(from, to, sink.format.channels.coerceAtLeast(1)).also {
                DesktopTrackLog.log("converting '${track.song.title}' from $from Hz to the stream's $to Hz")
                track.converter = it
            }
        val converted = converter.process(block, count)
        sourceReadCount = converter.outputCount
        return converted
    }

    /** Widens one track's samples, unless the audio is Dolby Atmos. */
    private fun widen(widener: DesktopSpatialAudio?, track: Track, samples: FloatArray, count: Int) {
        val processor = widener ?: return
        processor.enabled = spatialEnabled && !track.stream.isDolbyAtmos
        processor.process(samples, count)
    }

    /** The listener's own tuning, applied to one side of the mix. */
    private fun equalise(processor: DesktopEqualizer, samples: FloatArray, count: Int) {
        processor.setTuning(equalizerEnabled, equalizerCurve, equalizerBalance)
        processor.process(samples, count)
    }

    private fun stretch(samples: FloatArray, count: Int): Pair<FloatArray, Int> {
        val processor = speedProcessor ?: return samples to count
        processor.speed = playbackSpeed
        val out = processor.process(samples, count)
        return out to processor.outputCount
    }

    /** How many times the playing song has been opened again after being cut short; see [resumeIfCutShort]. */
    @Volatile private var resumes = 0

    /**
     * A streamed track that stopped well before its end — its decoder failed or stalled, or the
     * connection dropped and the stream simply ran out — is opened again from where it stopped,
     * on a fresh link, instead of being taken for finished. At most [MAX_RESUMES] times per play.
     */
    private fun resumeIfCutShort(track: Track): Boolean {
        if (resumes >= MAX_RESUMES) return false
        if (!track.stream.url.startsWith("http", ignoreCase = true)) return false
        val heardMs = _state.value.positionMs
        val durationMs = track.decoder.durationUs?.div(1_000)
        val early = durationMs != null && durationMs > 0 && heardMs < durationMs - CUT_SHORT_MARGIN_MS
        if (!track.decoder.failed && !early) return false
        resumes++
        val song = track.song
        DesktopTrackLog.log(
            "'${song.title}' stopped at ${heardMs / 1_000}s" +
                (durationMs?.let { " of ${it / 1_000}s" } ?: "") +
                (if (track.decoder.failed) " (decoder failed)" else " (stream ran out)") +
                "; opening it again from there",
        )
        current = null
        track.decoder.close()
        if (track.stream.sourceId == YOUTUBE_SOURCE_ID) StreamResolver.forgetUrl(song.videoId)
        scope.launch {
            loadInternal(song, playWhenReady = true, excludedSourceId = refusedSources[song.videoId], startAtMs = heardMs)
        }
        return true
    }

    private fun finishTrack(track: Track) {
        if (upcoming != null) {
            promoteUpcoming()
            return
        }
        track.finished = true
        sink.drain()
        current = null
        track.decoder.close()
        _state.update {
            it.copy(isPlaying = false, positionMs = it.durationMs, positionSampledAtNanos = System.nanoTime())
        }
        onEnded()
    }

    private fun promoteUpcoming() {
        val incoming = upcoming ?: return
        current?.decoder?.close()
        current = incoming
        // The equalisers swap with the tracks they belong to. The incoming one has been filtering
        // this track for the whole crossfade, and its sections — a 60 Hz shelf above all — are
        // ringing with that audio; handing the track over to the other one instead would hand it
        // the outgoing track's history at the seam.
        val promoted = equalizerIncoming
        equalizerIncoming = equalizer
        equalizer = promoted
        // Whichever is now idle starts the next incoming track clean.
        equalizerIncoming.reset()
        upcoming = null
        nextSong = null
        fadeRemaining = 0
        speedProcessor?.reset()
        // Where the incoming track really is, not where it starts. Published as
        // its start left the scrubber and the lyrics a whole fade behind the
        // audio, which only a manual seek could put right.
        // Less what is still queued in the sink: [playhead] restarts from the played-frame count
        // here, so the queued audio — this track's — is counted again as it plays out.
        val handoverUs = incoming.startUs + incomingElapsedUs() - queuedSourceUs()
        resetPlayhead(handoverUs)
        DesktopTrackLog.log(
            "crossfade complete: '${incoming.song.title}' resumes at " +
                "${"%.1f".format(handoverUs / 1_000_000.0)}s",
        )
        publishTrack(incoming, isPlaying = !paused, positionUs = handoverUs)
        incomingSourceFrames = 0.0
        val announced = displaySwitched
        endBlend()
        if (!announced) onCrossfaded(incoming.song)
    }

    /**
     * Moves the player onto the incoming song halfway through the blend: its title, its
     * artwork, its position — and the app's queue, through [onCrossfaded]. The audio is
     * untouched and keeps blending to the end; [promoteUpcoming] then only retires the
     * outgoing decoder.
     */
    private fun switchDisplay(incoming: Track) {
        synchronized(blendLock) { displaySwitched = true }
        DesktopTrackLog.log("blend midpoint: showing '${incoming.song.title}'")
        publishTrack(incoming, isPlaying = !paused, positionUs = incomingHeardUs(incoming))
        onCrossfaded(incoming.song)
    }

    /**
     * Clears the switched display a blend leaves behind and carries out a [prepareNext] that
     * arrived while it ran. Called however the blend ended.
     */
    private fun endBlend() {
        var had = false
        var next: Song? = null
        synchronized(blendLock) {
            displaySwitched = false
            had = hasDeferredNext
            next = deferredNext
            hasDeferredNext = false
            deferredNext = null
        }
        if (had) prepareNext(next)
    }

    /** Source time of audio written to the sink but not yet heard. */
    private fun queuedSourceUs(): Long {
        val rate = sink.format.sampleRate
        if (rate <= 0) return 0L
        val queued = (framesWritten - sink.framesPlayed()).coerceAtLeast(0L)
        return (queued * 1_000_000L / rate * playbackSpeed).toLong()
    }

    /** Where in the incoming track the listener is right now, mid-blend. */
    private fun incomingHeardUs(incoming: Track): Long =
        (incoming.startUs + incomingElapsedUs() - queuedSourceUs()).coerceAtLeast(incoming.startUs)

    private fun drainCommands() {
        while (true) {
            when (val command = commands.poll() ?: return) {
                is Command.Start -> startTrack(command.track, command.playWhenReady)
                is Command.ReplaceCurrent -> replaceCurrent(command.track, command.playWhenReady)
                is Command.Upcoming -> {
                    upcoming?.decoder?.close()
                    upcoming = command.track
                }
                is Command.ReplaceUpcoming -> {
                    val track = command.track
                    if (upcoming?.song?.videoId == track.song.videoId && fadeRemaining <= 0 && !displaySwitched) {
                        DesktopTrackLog.log(
                            "incoming '${track.song.title}' upgraded to " +
                                "${track.stream.format.summary.ifBlank { "another rendition" }} before its crossfade",
                        )
                        upcoming?.decoder?.close()
                        upcoming = track
                        settleIncomingSearch(track.song)
                    } else {
                        // The blend began while it was opening: it is heard on the playing deck instead.
                        track.decoder.close()
                        playingUpgrade(track.song, track.stream)
                    }
                }
                is Command.SeekTo -> performSeek(command.millis)
                Command.Reconfigure -> reconfigureSink()
                Command.ClearUpcoming -> {
                    upcoming?.decoder?.close()
                    upcoming = null
                    val wasBlending = fadeRemaining > 0
                    fadeRemaining = 0
                    if (wasBlending) endBlend()
                }
                Command.Flush -> {
                    current?.decoder?.close()
                    current = null
                    upcoming?.decoder?.close()
                    upcoming = null
                    fadeRemaining = 0
                    sink.flush()
                    framesWritten = sink.framesPlayed()
                    endBlend()
                }
            }
        }
    }

    /**
     * Installs a better rendition without treating it as a new queue item. Unlike a full
     * [Command.Flush], it leaves the prepared [upcoming] deck alone.
     */
    private fun replaceCurrent(track: Track, playWhenReady: Boolean) {
        // An upgrade that arrives after the handoff has begun is no longer worth interrupting the
        // audible transition. Keep the running pair intact and retire the unused decoder.
        if (fadeRemaining > 0 || displaySwitched) {
            track.decoder.close()
            return
        }
        sink.flush()
        framesWritten = sink.framesPlayed()
        startTrack(track, playWhenReady)
    }

    private fun startTrack(track: Track, playWhenReady: Boolean) {
        // Never the one being started: a restart of the current track would otherwise close the
        // decoder it is about to read from.
        if (current !== track) current?.decoder?.close()
        current = track
        fadeRemaining = 0

        val decoded = track.decoder.outputFormat
        // Only renegotiate when the device would actually have to change.
        val output = if (
            !sink.isOpen ||
            !sink.isUsingSelection(DesktopAudioDevices.selected.value) ||
            sink.format.sampleRate != decoded.sampleRate ||
            sink.format.channels != decoded.channels
        ) {
            sink.open(decoded.copy(bytesPerSample = precisionBytes(), isFloat = preferFloat))
        } else {
            Result.success(sink.format)
        }
        output.onFailure { failure ->
            paused = true
            DesktopTrackLog.log("audio output failed: ${failure.message}")
            _state.update { it.copy(isPlaying = false, error = "No audio output: ${failure.message}") }
            return
        }
        sink.gain = volume
        framesWritten = sink.framesPlayed()
        speedProcessor = DesktopAudioSpeed(sink.format.channels, sink.format.sampleRate)
        spatial = DesktopSpatialAudio(sink.format.channels, sink.format.sampleRate)
        spatialIncoming = DesktopSpatialAudio(sink.format.channels, sink.format.sampleRate)
        equalizer.configure(sink.format.channels, sink.format.sampleRate)
        equalizerIncoming.configure(sink.format.channels, sink.format.sampleRate)
        silence = DesktopSilenceSkipper(sink.format.channels, sink.format.sampleRate)
            .apply { enabled = skipSilenceEnabled }
        resetPlayhead(track.startUs)
        paused = !playWhenReady
        publishTrack(track, isPlaying = playWhenReady)
    }

    /** Reopens the output on the current decoder, keeping the track playing. */
    private fun reconfigureSink() {
        val track = current ?: return
        val decoded = track.decoder.outputFormat
        // Where the next block written carries on from: what was queued on the old line is dropped
        // with it, and the decoder is already past it.
        val positionUs = playhead.peek(framesWritten)
        sink.open(decoded.copy(bytesPerSample = precisionBytes(), isFloat = preferFloat))
            .onSuccess {
                sink.gain = volume
                framesWritten = sink.framesPlayed()
                buildChain()
                // A reopened line counts frames from zero again, so the clock has to be rebased
                // onto wherever the track had got to.
                resetPlayhead(positionUs)
            }
            .onFailure { failure ->
                _state.update { it.copy(error = "No audio output: ${failure.message}") }
            }
    }

    private fun buildChain() {
        speedProcessor = DesktopAudioSpeed(sink.format.channels, sink.format.sampleRate)
        spatial = DesktopSpatialAudio(sink.format.channels, sink.format.sampleRate)
        spatialIncoming = DesktopSpatialAudio(sink.format.channels, sink.format.sampleRate)
        equalizer.configure(sink.format.channels, sink.format.sampleRate)
        equalizerIncoming.configure(sink.format.channels, sink.format.sampleRate)
        silence = DesktopSilenceSkipper(sink.format.channels, sink.format.sampleRate)
            .apply { enabled = skipSilenceEnabled }
    }

    private fun performSeek(millis: Long) {
        // Past the midpoint the listener is looking at — and seeking in — the incoming song, so
        // the blend is finished on the spot and the seek lands on that one.
        if (displaySwitched && upcoming != null) promoteUpcoming()
        val track = current ?: return
        val landed = track.decoder.seek(millis * 1_000)
        // TEMP seek diagnostics.
        DesktopTrackLog.log("seek performed: ${millis}ms on '${track.song.title}' ${if (landed) "ok" else "FAILED"}")
        // A crossfade's buffer still holds audio from before the seek, which would play first.
        track.dropBuffer()
        sink.flush()
        framesWritten = sink.framesPlayed()
        speedProcessor?.reset()
        spatial?.reset()
        spatialIncoming?.reset()
        // A seek is not a continuous signal, so the filters are cleared rather than left ringing
        // with the audio from before it — a strong band otherwise rings that state out over the
        // first moments of the new position.
        equalizer.reset()
        equalizerIncoming.reset()
        silence?.reset()
        resetPlayhead(millis * 1_000)
        // Cleared by [play] once the first of the new position's audio is on its way out.
        _state.update {
            it.copy(
                positionMs = millis,
                positionSampledAtNanos = System.nanoTime(),
                seeks = it.seeks + 1,
                awaitingAudio = true,
            )
        }
    }

    /** The track a second look is running for, started as it began playing. */
    @Volatile
    private var searchingBetterFor: String? = null

    /**
     * The incoming track whose raced resolve is still waiting on a better copy — see
     * [upgradeIncoming]. Separate from [searchingBetterFor] because both can be running at once:
     * the playing track's search and the next one's.
     */
    @Volatile
    private var incomingSearchingFor: String? = null

    /** How much of the incoming track the blend has already played, in source time. */
    private fun incomingElapsedUs(): Long =
        (incomingSourceFrames * 1_000_000.0 / sink.format.sampleRate.coerceAtLeast(1)).toLong()

    private fun publishTrack(track: Track, isPlaying: Boolean, positionUs: Long = track.startUs) {
        _state.value = DesktopPlaybackState(
            song = track.song,
            isPlaying = isPlaying,
            volume = volume,
            isLoading = false,
            positionMs = positionUs / 1_000,
            positionSampledAtNanos = System.nanoTime(),
            // A track opened, or the playing one replaced, starts the playhead somewhere new.
            seeks = _state.value.seeks + 1,
            durationMs = (track.decoder.durationUs ?: 0L) / 1_000,
            // What the decoder is actually being fed, falling back to what the source promised only
            // until something has been measured.
            streamFormat = track.decoder.measuredFormat ?: track.stream.format,
            streamSourceId = track.stream.sourceId,
            searchingBetter = track.song.videoId.let { it == searchingBetterFor || it == incomingSearchingFor },
        )
    }

    /** Position from what the device has actually rendered, not from what has been decoded. */
    private fun publishPosition(track: Track) {
        val format = sink.format
        if (format.sampleRate == 0) return
        if (displaySwitched) {
            val incoming = upcoming ?: return
            val positionMs = incomingHeardUs(incoming) / 1_000
            val sampledAt = System.nanoTime()
            if (_state.value.positionMs / 250 == positionMs / 250) return
            _state.update {
                it.copy(
                    positionMs = positionMs,
                    positionSampledAtNanos = sampledAt,
                    isPlaying = !paused,
                )
            }
            return
        }
        val positionMs = (playhead.at(sink.framesPlayed()) / 1_000).coerceAtLeast(0)
        // Taken with the reading, here on the audio thread: see DesktopPlaybackState.
        val sampledAt = System.nanoTime()
        if (_state.value.song?.videoId != track.song.videoId) return
        // Checked every block, not only when the published clock moves: the crossfade starts at
        // the block it is due on.
        maybeStartCrossfade(track, positionMs)
        if (_state.value.positionMs / 250 == positionMs / 250) return
        _state.update {
            it.copy(
                positionMs = positionMs,
                positionSampledAtNanos = sampledAt,
                isPlaying = !paused,
            )
        }
    }

    /**
     * Starts the crossfade into [upcoming] once the playing track is within [crossfadeSeconds] of
     * its end: Android's standard crossfade, an equal-power fade over the last seconds.
     */
    private fun maybeStartCrossfade(track: Track, positionMs: Long) {
        val fadeSeconds = crossfadeSeconds
        if (fadeSeconds <= 0 || fadeRemaining > 0) return
        val duration = (track.decoder.durationUs ?: return) / 1_000
        if (duration <= 0) return
        val startMs = (duration - fadeSeconds * 1_000L).coerceAtLeast(0L)
        val incoming = upcoming
        if (incoming == null) {
            // A next track held back from read-ahead is resolved shortly before its crossfade.
            nextSong?.let { armAddonUpcoming(it, startMs, positionMs) }
            return
        }
        if (positionMs < startMs) return
        // What is left of the outgoing track, so a crossfade that starts late still ends with it.
        val seconds = ((duration - positionMs) / 1_000.0).coerceIn(MIN_FADE_SECONDS, fadeSeconds.toDouble())
        DesktopTrackLog.log("crossfade into '${incoming.song.title}': ${"%.1f".format(seconds)}s")
        fadeTotal = (seconds * sink.format.sampleRate * sink.format.channels).toInt().coerceAtLeast(1)
        fadeRemaining = fadeTotal
        incomingSourceFrames = 0.0
    }

    /**
     * Resolves the held-back addon track once its crossfade is [ADDON_ARM_LEAD_MS] away — Android's
     * arming, with a longer lead because an addon is slower to answer than a cache.
     */
    private fun armAddonUpcoming(song: Song, startMs: Long, positionMs: Long) {
        if (awaitingArm.get() !== song) return
        if (startMs - positionMs > ADDON_ARM_LEAD_MS) return
        // Whichever of this thread and a newer [prepareNext] gets there first owns it.
        if (!awaitingArm.compareAndSet(song, null)) return
        DesktopTrackLog.log(
            "arming '${song.title}' ${"%.1f".format((startMs - positionMs).coerceAtLeast(0) / 1_000.0)}s " +
                "before its crossfade",
        )
        resolveUpcoming(song, race = true)
    }

    private fun closeEverything() {
        current?.decoder?.close()
        upcoming?.decoder?.close()
        current = null
        upcoming = null
        sink.close()
    }

    // ---- output precision ------------------------------------------------

    @Volatile private var preferFloat = false
    @Volatile private var spatialEnabled = false

    @Volatile private var equalizerEnabled = false

    @Volatile private var equalizerCurve: EqCurve = EqCurve.FLAT

    @Volatile private var equalizerBalance = 0f
    @Volatile private var skipSilenceEnabled = false

    /**
     * Aims the equaliser.
     *
     * The curve is rendered by the caller because working out the make-up attenuation walks the
     * whole response ([EqCurve]), and the audio thread is the one place that must not do that.
     */
    fun setEqualizer(enabled: Boolean, curve: EqCurve, balance: Float) {
        equalizerCurve = curve
        equalizerBalance = balance.coerceIn(-1f, 1f)
        equalizerEnabled = enabled
    }

    fun setSpatialAudio(enabled: Boolean) {
        spatialEnabled = enabled
    }

    /** Android's "Skip silence", on the same terms. */
    fun setSkipSilence(enabled: Boolean) {
        skipSilenceEnabled = enabled
        if (!enabled) silence?.reset()
    }

    private fun precisionBytes(): Int = if (preferFloat) 4 else 2

    /** Android's "Output precision", which is two rungs there and two here. */
    fun setOutputPrecision(mode: String) {
        val wanted = mode.uppercase() == "FLOAT_32"
        if (wanted == preferFloat) return
        preferFloat = wanted
        commands += Command.Reconfigure
    }

    /**
     * The whole signal chain as it stands, for the pipeline readout: what arrived, what decoded it,
     * whether it is being resampled, what is processing it, and what it is being written to.
     */
    internal fun pipeline(): DesktopAudioPipeline {
        val track = current
        val decoded = track?.decoder?.outputFormat
        val out = sink.format
        return DesktopAudioPipeline(
            sourceFormat = track?.stream?.format,
            decoderName = track?.stream?.format?.codec,
            decodedSampleRateHz = decoded?.sampleRate,
            decodedChannels = decoded?.channels,
            outputSampleRateHz = out.sampleRate.takeIf { sink.isOpen },
            outputChannels = out.channels.takeIf { sink.isOpen },
            outputIsFloat = out.isFloat.takeIf { sink.isOpen },
            outputBytesPerSample = out.bytesPerSample.takeIf { sink.isOpen },
            deviceName = sink.deviceName,
            bufferBytes = sink.bufferBytes,
            equalizerEnabled = equalizerEnabled,
            skipSilence = skipSilenceEnabled,
        )
    }

    /** What the device actually accepted, for the settings screen to report. */
    fun outputSummary(): String = if (!sink.isOpen) "Not started" else with(sink.format) {
        val depth = if (isFloat) "32-bit float" else "${bytesPerSample * 8}-bit"
        "$depth · ${sampleRate / 1000.0} kHz · ${if (channels == 2) "stereo" else "$channels ch"}"
    }

    companion object {
        /** How many times a lossy substitute is asked to be beaten before the question is closed. */
        private const val LOSSLESS_FOLLOW_UPS = 2

        /** Times one play of a song may be opened again after being cut short. */
        private const val MAX_RESUMES = 2

        /** Ending more than this before the stated duration is being cut short, not finishing. */
        private const val CUT_SHORT_MARGIN_MS = 8_000L

        /** Avoid a decoder seek for sub-tick drift while an upgraded rendition is opening. */
        private const val UPGRADE_RESEEK_THRESHOLD_MS = 250L

        /** Where in a blend the player moves to the incoming song: halfway, as on Android. */
        private const val DISPLAY_SWITCH_AT = 0.5f

        private const val MIX_END_PADDING_FRAMES = 2_048
        private const val DEFAULT_BUFFER_OUTPUT_SAMPLES = 4_096

        /** Frames the crossfade's gains hold for before they are worked out again. */
        private const val GAIN_STEP_FRAMES = 64

        /** The shortest crossfade, for one that starts with less than this left. */
        private const val MIN_FADE_SECONDS = 1.0

        /**
         * How far ahead of its transition a held-back addon track is resolved and opened. Android
         * arms 4s ahead from a disk cache; an addon has a network round trip or two and a fresh
         * stream to open, and an incoming track that is not ready by the transition misses it.
         */
        private const val ADDON_ARM_LEAD_MS = 15_000L

        /** How long a better copy waits for the blend into its track to finish: up to a minute. */
        private const val BLEND_WAIT_POLLS = 300
        private const val BLEND_WAIT_POLL_MS = 200L

        const val MAX_CROSSFADE_SECONDS = 12
    }
}

/** The id [DesktopStreamClient] stamps on YouTube streams. */
private const val YOUTUBE_SOURCE_ID = "youtube"
