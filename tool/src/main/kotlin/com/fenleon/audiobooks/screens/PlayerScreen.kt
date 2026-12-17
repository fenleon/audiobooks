package com.fenleon.audiobooks.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.fenleon.audiobooks.AudiobookLibrary
import com.fenleon.audiobooks.AppLightViewModel
import com.fenleon.audiobooks.PlayerSession
import com.fenleon.audiobooks.matchesBookQueue
import com.fenleon.audiobooks.queueIds
import com.fenleon.audiobooks.chapterIndexAt
import com.fenleon.audiobooks.chapterLabel
import com.fenleon.audiobooks.embeddedChapters
import com.fenleon.audiobooks.formatSpeed
import com.fenleon.audiobooks.formatTime
import com.fenleon.audiobooks.formatRemainingListeningTime
import com.fenleon.audiobooks.formatChapterTimeRemaining
import com.fenleon.audiobooks.library.Audiobook
import com.fenleon.audiobooks.library.AudiobookProgressStore
import com.fenleon.audiobooks.library.BookMetadataStore
import com.fenleon.audiobooks.library.withEffectiveMetadata
import com.fenleon.audiobooks.library.EmbeddedChapter
import com.fenleon.audiobooks.library.PlaybackSettingsStore
import com.fenleon.audiobooks.partStartMs
import com.fenleon.audiobooks.settleReopenToPlayer
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioPlayback
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioSource
import com.thelightphone.sdk.audio.LightAudioUsage
import com.thelightphone.sdk.audio.LightMediaMetadata
import com.thelightphone.sdk.audio.LightPlayerSpec
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTouchableProgressBar
import com.thelightphone.sdk.ui.lightClickable
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Everything the player screen renders, live or preview. */
data class PlayerUiState(
    /** Whether the player is showing this book's live playback (vs a static preview). */
    val live: Boolean,
    val title: String,
    val author: String?,
    val partIndex: Int,
    val partCount: Int,
    /** Position on the book's global timeline. */
    val positionMs: Long,
    /** The book's total duration (metadata, refreshed from saved progress). */
    val durationMs: Long,
    val playing: Boolean,
    val speed: Float,
    val error: String?,
)

class PlayerViewModel(
    private val book: Audiobook,
    private val audio: LightAudio,
) : AppLightViewModel<Unit>() {

    /** This screen is the (possibly stale) Player for [book] — settles the
     *  reopen itself in onScreenShow instead of letting the base do it. */
    override val reopenBook: Audiobook? = book

    private val _ui = MutableStateFlow(
        PlayerUiState(
            live = false,
            title = book.title,
            author = book.author.takeIf { it.isNotBlank() },
            partIndex = savedPartIndex(book),
            partCount = book.parts.size,
            positionMs = book.positionMilliseconds,
            durationMs = book.durationMilliseconds,
            playing = false,
            speed = 1f,
            error = null,
        ),
    )
    val ui = _ui.asStateFlow()

    /** True once this book has been played at least once in this player
     *  session; the skip controls stay visible from then on, even when paused. */
    val hasPlayed = MutableStateFlow(false)

    private var playerHandle: LightAudioPlayer? = null
    private var observedHandle: LightAudioPlayer? = null
    private var observationJob: kotlinx.coroutines.Job? = null
    private var autoPlayNext = true
    private val progressWriteMutex = Mutex()
    private var lastSavedAt = 0L
    /** Wall-clock time of the last pause observed by this VM (0 = none). */
    private var lastPausedAt = 0L
    private var lastPartIndex = -1
    private var lastChapterPartIndex = -1
    private var lastChapterIndex = -1
    private var pendingSeekMs: Long? = null
    private var resettingProgress = false

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        viewModelScope.launch {
            // Reopen-to-Player cascade: settle if this is the playing book's
            // Player, pop if it is a stale preview of another book.
            if (settleReopenToPlayer(screen, book)) return@launch
            // Global settings are read from the in-process store; the player
            // applies them.
            autoPlayNext = withContext(Dispatchers.IO) { PlaybackSettingsStore.autoPlayNext }
            val speed = withContext(Dispatchers.IO) { PlaybackSettingsStore.playbackSpeed }
            _ui.update { it.copy(speed = speed) }
            if (PlayerSession.monitoredHandle != null && PlayerSession.loadedBookId != book.id) return@launch
            val p = player() ?: return@launch
            if (ownsQueue(p)) {
                p.speed = speed
                adoptLive(p)
            }
        }
    }

    private val expectedQueue = book.queueIds()

    private fun ownsQueue(p: LightAudioPlayer): Boolean =
        playerHandle === p && PlayerSession.loadedBookId == book.id &&
            matchesBookQueue(expectedQueue, p.queue.value.map { it.id }, p.currentMediaItemIndex.value)

    // SDK readiness only guarantees a connection. Keep the last valid bookmark
    // in preview until explicit Play if the detached queue disappeared or changed.
    private fun reconcileQueue(p: LightAudioPlayer) {
        if (playerHandle !== p) return
        if (ownsQueue(p)) {
            observe(p)
            return
        }
        observationJob?.cancel()
        observedHandle = null
        if (PlayerSession.loadedBookId == book.id) {
            PlayerSession.loadedBookId = null
            PlayerSession.isPlaying = false
        }
        pendingSeekMs = null
        lastPartIndex = -1
        _ui.update { it.copy(live = false, playing = false) }
    }

    /** The detached handle for this screen, created on first need and released
     *  when the screen is popped (releasing does not stop detached playback). */
    private suspend fun player(): LightAudioPlayer? {
        if (playerHandle == null) playerHandle = PlayerSession.takeMonitoredHandle()
        playerHandle?.let { h ->
            // Upstream SDK: awaitReady() returning true is the reuse gate (the
            // fork's isSessionAlive() command probe is not available here; a
            // dead-binder wedge would surface as the timeout below).
            if (withTimeoutOrNull(READY_TIMEOUT_MS) { h.awaitReady() } == true) {
                reconcileQueue(h)
                return h
            }
            // The controller connection can die without emitting Unavailable
            // (LP3 cached-app freezer unfreeze) — awaitReady would suspend
            // forever and every action path hangs silently. Drop and rebuild.
            runCatching { h.release() }
            playerHandle = null
        }
        val p = runCatching {
            audio.newPlayer(
                LightPlayerSpec(usage = LightAudioUsage.Speech, playback = LightAudioPlayback.Detached),
            )
        }.getOrNull() ?: return null
        playerHandle = p
        return if (withTimeoutOrNull(READY_TIMEOUT_MS) { p.awaitReady() } == true) {
            reconcileQueue(p)
            p
        } else {
            runCatching { p.release() }
            playerHandle = null
            null
        }
    }

    private fun adoptLive(p: LightAudioPlayer) {
        _ui.update { it.copy(live = true) }
        if (p.isPlaying.value) hasPlayed.value = true
        PlayerSession.isPlaying = p.isPlaying.value
        observe(p)
        refreshState(p)
    }

    /** Wires the SDK player's flows to this screen's state. Re-runs on handle
     *  rebuild: the old handle's collectors are cancelled with it. */
    private fun observe(p: LightAudioPlayer) {
        if (observedHandle === p) return
        observedHandle = p
        observationJob?.cancel()
        var pauseBoundary: Pair<Int, Long>? = null // part index and position within that part
        observationJob = viewModelScope.launch {
            launch {
                p.queue.collect { if (!ownsQueue(p)) reconcileQueue(p) }
            }
            launch {
                var wasPlaying = false
                p.isPlaying.collect { playing ->
                    if (!ownsQueue(p)) return@collect
                    val justStopped = wasPlaying && !playing
                    wasPlaying = playing
                    _ui.update { it.copy(playing = playing) }
                    PlayerSession.isPlaying = playing
                    if (!playing && _ui.value.live) {
                        lastPausedAt = System.currentTimeMillis()
                        // The SDK publishes its final position after the playing flag.
                        kotlinx.coroutines.yield()
                        if (ownsQueue(p) && !p.isPlaying.value && pendingSeekMs == null) {
                            val index = p.currentMediaItemIndex.value
                            val boundaryMs = pauseBoundary?.takeIf { it.first == index }?.second
                            pauseBoundary = null
                            if (justStopped && boundaryMs == null && !p.playWhenReady.value &&
                                !resettingProgress && index >= 0 && playerHandle === p &&
                                PlayerSession.loadedBookId == book.id
                            ) {
                                // External pause. Settling replaces this observer, so run
                                // it in the ViewModel scope like the in-app pause path.
                                viewModelScope.launch { settlePause(p) }
                                return@collect
                            }
                            if (boundaryMs != null) p.seekTo(boundaryMs)
                            refreshState(p)
                            if (boundaryMs != null) {
                                val start = partStartMs(book, index) + boundaryMs
                                _ui.update { it.copy(positionMs = start) }
                            }
                            saveProgress()
                        }
                    }
                }
            }
            launch {
                p.currentMediaItemIndex.collect { index ->
                    if (!ownsQueue(p)) {
                        reconcileQueue(p)
                        return@collect
                    }
                    // With Auto-Play off, a queue advance is a chapter boundary:
                    // pause at the new part's start instead of flowing into it.
                    if (index > lastPartIndex && lastPartIndex >= 0 &&
                        _ui.value.playing && !autoPlayNext
                    ) {
                        pauseBoundary = index to 0L
                        p.pause()
                    }
                    lastPartIndex = index
                    refreshState(p)
                }
            }
            launch {
                p.durationMs.collect { duration ->
                    if (!ownsQueue(p)) return@collect
                    // A pending seek applies once its target item's duration
                    // resolves (LightAudioPlayer clamps seeks to a known duration).
                    if (duration > 0) {
                        val pending = pendingSeekMs
                        if (pending != null) {
                            pendingSeekMs = null
                            p.seekTo(pending)
                            refreshState(p)
                        }
                    }
                }
            }
            launch {
                p.positionMs.collect {
                    if (!ownsQueue(p)) return@collect
                    refreshState(p)
                    if (_ui.value.live && p.isPlaying.value && pendingSeekMs == null) {
                        crossedChapterStart(p)?.let { start ->
                            pauseBoundary = p.currentMediaItemIndex.value to start
                            p.pause()
                        }
                    }
                }
            }
            launch {
                p.error.collect { error ->
                    _ui.update { it.copy(error = error?.let { e -> "${e.kind}: ${e.diagnostic}" }) }
                }
            }
            // Periodic progress persistence while playing.
            launch {
                while (isActive) {
                    delay(1000)
                    if (p.isPlaying.value && _ui.value.live) {
                        if (System.currentTimeMillis() - lastSavedAt >= SAVE_INTERVAL_MS) {
                            saveProgress()
                        }
                    }
                }
            }
        }
    }

    private fun refreshState(p: LightAudioPlayer) {
        if (!_ui.value.live || !ownsQueue(p) || pendingSeekMs != null) return
        val index = p.currentMediaItemIndex.value
        _ui.update {
            it.copy(
                partIndex = index,
                positionMs = partStartMs(book, index) + p.positionMs.value.coerceAtLeast(0),
                playing = p.isPlaying.value,
            )
        }
    }

    /** Loads this book on the player (replacing whatever was loaded). */
    private suspend fun queueBook(
        p: LightAudioPlayer,
        positionMs: Long = _ui.value.positionMs,
        autoPlay: Boolean,
    ) {
        val references = book.parts.map { it.playbackReference }.filter { it.isNotBlank() }
            .ifEmpty { listOf(book.playbackReference) }
        if (references.isEmpty()) return
        val items = references.map { reference ->
            LightAudioItem(
                // Library files are read directly by absolute path (Rung-1
                // fold — formerly content URIs through the merged provider).
                source = LightAudioSource.FileSource(File(reference)),
                metadata = LightMediaMetadata(
                    title = book.title,
                    artist = book.author.takeIf { it.isNotBlank() },
                ),
            )
        }
        // An ended book restarts from the beginning, like the old player did:
        // queueing at the saved end position would play a fraction of a second
        // and stop. Only the explicit play path restarts — opening paused at a
        // chapter keeps the exact position.
        val restarted = autoPlay && book.durationMilliseconds > 0 &&
            positionMs >= book.durationMilliseconds - END_EPSILON_MS
        val target = if (restarted) {
            0L
        } else {
            positionMs.coerceAtLeast(0)
        }
        val startIndex = locatePart(target).coerceIn(0, items.lastIndex)
        val within = target - partStartMs(book, startIndex)
        pendingSeekMs = null
        p.setMediaQueue(items, startIndex)
        p.speed = _ui.value.speed
        PlayerSession.loadedBookId = book.id
        lastPartIndex = startIndex
        lastChapterPartIndex = startIndex
        lastChapterIndex = chapterIndexAt(chaptersFor(startIndex), within)
        _ui.update {
            it.copy(
                live = true,
                partIndex = startIndex,
                positionMs = target,
                durationMs = book.durationMilliseconds,
            )
        }
        pendingSeekMs = within
        adoptLive(p)
        applyPendingSeek(p)
        if (restarted) {
            // Persist the restart immediately — otherwise the saved end
            // position lingers (chapter pickers, reopen) until the first
            // periodic save.
            saveProgress()
        }
        if (autoPlay) playAndRecord(p)
    }

    /** Record only actual playback of this book, not opening a preview or rescan. */
    private suspend fun playAndRecord(p: LightAudioPlayer) {
        p.play()
        val started = withTimeoutOrNull(20_000L) {
            kotlinx.coroutines.flow.combine(p.isPlaying, p.queue) { playing, queue ->
                playing && queue.map { it.id } == expectedQueue
            }.first { it }
        } == true
        if (started && ownsQueue(p)) {
            try {
                withContext(Dispatchers.IO) {
                    AudiobookProgressStore.recordPlaybackStarted(book)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Audiobooks", "Could not save playback history", e)
            }
        }
    }

    private suspend fun settlePause(p: LightAudioPlayer) {
        if (p !== playerHandle || p.isPlaying.value || pendingSeekMs != null || resettingProgress) return
        val index = p.currentMediaItemIndex.value
        // The detached controller estimates the stop. Read the settled service
        // position, then publish it to Android and disk at the same millisecond.
        observationJob?.cancel()
        p.release()
        playerHandle = null
        val paused = player() ?: return
        if (!ownsQueue(paused) || paused.isPlaying.value || paused.playWhenReady.value ||
            index < 0 || paused.currentMediaItemIndex.value != index ||
            PlayerSession.loadedBookId != book.id || pendingSeekMs != null || resettingProgress
        ) return
        paused.speed = _ui.value.speed
        val position = paused.positionMs.value
        // Unknown durations clamp seeks to zero.
        if (position in 0 until paused.durationMs.value) paused.seekTo(position)
        refreshState(paused)
        saveProgress()
    }

    fun togglePlay() {
        viewModelScope.launch {
            val p = player() ?: return@launch
            hasPlayed.value = true
            if (_ui.value.live && _ui.value.playing) {
                p.pause()
                refreshState(p)
                lastPausedAt = System.currentTimeMillis()
                saveProgress()
                settlePause(p)
            } else if (_ui.value.live) {
                maybeRestartEnded(p)
                maybeRewindAfterPause(p)
                playAndRecord(p)
            } else {
                // In preview the play button means "play this book" even if
                // another book is currently playing — never pause the other
                // book from here; queueing this one replaces it.
                queueBook(p, autoPlay = true)
            }
        }
    }

    fun seekBy(deltaMilliseconds: Long) {
        viewModelScope.launch {
            if (!_ui.value.live) return@launch
            val p = player() ?: return@launch
            seekToGlobal(p, _ui.value.positionMs + deltaMilliseconds)
        }
    }

    fun seekToFraction(fraction: Float) {
        viewModelScope.launch {
            if (!_ui.value.live) return@launch
            val p = player() ?: return@launch
            val chapter = chapterTime(book, _ui.value)
            val start = chapter?.startMs ?: 0L
            val duration = chapter?.durationMs ?: _ui.value.durationMs
            if (duration <= 0) return@launch
            seekToGlobal(p, start + (duration * fraction.coerceIn(0f, 1f)).toLong())
        }
    }

    /** Seeks on the book's global timeline, crossing part boundaries. */
    private fun seekToGlobal(p: LightAudioPlayer, targetMs: Long) {
        if (!ownsQueue(p)) return
        val total = book.durationMilliseconds
        val target = targetMs.coerceIn(0, total.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val part = locatePart(target)
        val current = p.currentMediaItemIndex.value.coerceAtLeast(0)
        val within = target - partStartMs(book, part)
        if (part != current) {
            repeat((part - current).coerceAtLeast(0)) { p.skipToNext() }
            repeat((current - part).coerceAtLeast(0)) { p.skipToPrevious() }
            // With Auto-Play off, crossing into another chapter pauses there —
            // a manual skip past a chapter end behaves like a natural chapter
            // boundary instead of flowing into the next chapter.
            if (!autoPlayNext) p.pause()
        }
        lastPartIndex = part
        lastChapterPartIndex = part
        lastChapterIndex = chapterIndexAt(chaptersFor(part), within)
        pendingSeekMs = within
        applyPendingSeek(p)
        _ui.update { it.copy(partIndex = part, positionMs = target) }
        // Persist the seek target itself: the target item's duration is still
        // resolving right after a skip, so a quick exit must not resume wrong.
        saveProgress()
    }

    private fun applyPendingSeek(p: LightAudioPlayer) {
        val pending = pendingSeekMs ?: return
        if (p.durationMs.value > 0) {
            pendingSeekMs = null
            p.seekTo(pending)
            refreshState(p)
        }
    }

    /** Jumps to a chapter on this book. From a preview (book not loaded) this
     *  loads the book paused at the chapter — never touching whatever else is
     *  playing; once live it seeks, preserving the play/pause state. */
    fun jumpToChapter(index: Int) {
        viewModelScope.launch {
            val p = player() ?: return@launch
            val chapters = embeddedChapters(book)
            if (!_ui.value.live) {
                if (chapters.isNotEmpty()) {
                    queueBook(p, positionMs = chapters[index].startMs, autoPlay = false)
                } else {
                    // Folder books: the part's global start is the target — the
                    // saved position must not win (a finished book would load
                    // its end, where Play only restarts from chapter 1).
                    queueBook(p, positionMs = partStartMs(book, index), autoPlay = false)
                }
            } else if (chapters.isNotEmpty()) {
                seekToGlobal(p, chapters[index].startMs)
            } else {
                seekToGlobal(p, partStartMs(book, index))
            }
        }
    }

    fun setSpeed(value: Float) {
        _ui.update { it.copy(speed = value) }
        (playerHandle ?: PlayerSession.monitoredHandle)?.speed = value
        viewModelScope.launch {
            withContext(Dispatchers.IO) { PlaybackSettingsStore.playbackSpeed = value }
        }
    }

    private fun maybeRestartEnded(p: LightAudioPlayer) {
        // An ended book restarts from the beginning, like the old player did.
        if (!p.isPlaying.value && p.durationMs.value > 0 &&
            p.currentMediaItemIndex.value == book.parts.size - 1 &&
            p.positionMs.value >= p.durationMs.value - END_EPSILON_MS
        ) {
            seekToGlobal(p, 0L)
        }
    }

    /** A resume after a long pause jumps back a few seconds so the listener
     *  re-orients before the story continues (baked in, no toggle). */
    private fun maybeRewindAfterPause(p: LightAudioPlayer) {
        if (lastPausedAt == 0L) return
        if (System.currentTimeMillis() - lastPausedAt < REWIND_GAP_MS) return
        seekToGlobal(p, _ui.value.positionMs - REWIND_MS)
    }

    /** Refresh the displayed labels only; do not alter the live audio queue. */
    fun refreshDisplayedMetadata() {
        viewModelScope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    book.withEffectiveMetadata(BookMetadataStore.read(book.source, book.id))
                }
                _ui.update {
                    it.copy(
                        title = updated.title,
                        author = updated.author.takeIf(String::isNotBlank),
                    )
                }
            } catch (e: Exception) {
                System.err.println("Audiobooks: unable to refresh edited book labels: ${e.message}")
            }
        }
    }

    /** Pause/reset only this screen's loaded queue; never touch previewed audio. */
    suspend fun clearBookProgress() {
        if (PlayerSession.loadedBookId != book.id) {
            clearStoredProgress(book)
            return
        }
        resettingProgress = true
        try {
            val p = player() ?: throw java.io.IOException("Player unavailable for progress reset")
            if (!ownsQueue(p)) {
                clearStoredProgress(book)
                showClearedProgress()
                return
            }
            try {
                clearLoadedProgress(p, book)
            } catch (e: QueueResetFailed) {
                // The reset on disk is final. Never resume or checkpoint this stale handle.
                observationJob?.cancel()
                playerHandle = null
                p.release()
                _ui.update { it.copy(live = false) }
                showClearedProgress()
                throw e
            }
            showClearedProgress()
        } finally {
            resettingProgress = false
        }
    }

    fun showClearedProgress() {
        pendingSeekMs = null
        _ui.update { it.copy(positionMs = 0L, partIndex = 0, playing = false) }
    }

    private fun saveProgress() {
        if (!_ui.value.live || resettingProgress || !ownsQueue(playerHandle ?: return)) return
        lastSavedAt = System.currentTimeMillis()
        val state = _ui.value
        val generation = AudiobookProgressStore.progressGeneration(book.source, book.id)
        viewModelScope.launch {
            // Preserve snapshot order if a periodic save overlaps the pause correction.
            progressWriteMutex.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        AudiobookProgressStore.saveLocal(book, state.positionMs, state.durationMs,
                            state.speed, expectedGeneration = generation)
                    } catch (e: java.io.IOException) {
                        android.util.Log.w("Audiobooks", "Could not save playback progress", e)
                    }
                }
            }
        }
    }

    /** Index of the part containing [positionMs] on the global timeline (part 0 for single-file books). */
    private fun locatePart(positionMs: Long): Int {
        val durations = book.parts.map { it.durationMilliseconds.coerceAtLeast(0) }
        if (durations.isEmpty()) return 0
        var remaining = positionMs.coerceAtLeast(0)
        durations.forEachIndexed { index, duration ->
            if (remaining < duration) return index
            remaining -= duration
        }
        return durations.lastIndex
    }

    /** Embedded chapters of the given part (single-file books with embedded chapters). */
    private fun chaptersFor(index: Int): List<EmbeddedChapter> =
        book.parts.getOrNull(index)?.chapters.orEmpty()

    private fun crossedChapterStart(p: LightAudioPlayer): Long? {
        val index = p.currentMediaItemIndex.value
        val chapters = chaptersFor(index)
        val current = chapterIndexAt(chapters, p.positionMs.value)
        val previous = lastChapterIndex
        val crossed = index == lastChapterPartIndex && previous >= 0 && current > previous
        lastChapterPartIndex = index
        lastChapterIndex = if (crossed && !autoPlayNext) previous + 1 else current
        return if (crossed && !autoPlayNext) chapters[lastChapterIndex].startMs else null
    }

    override fun onCleared() {
        observationJob?.cancel()
        playerHandle?.let { handle ->
            if (_ui.value.live && ownsQueue(handle)) {
                PlayerSession.monitor(book, handle)
            } else handle.release()
        }
        playerHandle = null
        super.onCleared()
    }

    private companion object {
        const val SAVE_INTERVAL_MS = 7_000L
        const val END_EPSILON_MS = 1_500L
        /** Rewind-on-resume: pause gap threshold and the jump back. */
        const val REWIND_GAP_MS = 5 * 60 * 1000L
        const val REWIND_MS = 15_000L
        /** How long a player handle gets to connect before it is replaced. */
        const val READY_TIMEOUT_MS = 3_000L
    }
}

class PlayerScreen(
    private val sealedActivity: SealedLightActivity,
    private val book: Audiobook,
) : LightScreen<Unit, PlayerViewModel>(sealedActivity) {

    override val viewModelClass: Class<PlayerViewModel>
        get() = PlayerViewModel::class.java

    override fun createViewModel(): PlayerViewModel {
        AudiobookLibrary.init(lightContext.filesDir)
        return PlayerViewModel(
            book = book,
            audio = DefaultLightAudio(sealedActivity),
        )
    }

    @Composable
    override fun Content() {
        val ui by viewModel.ui.collectAsState()
        val hasPlayed by viewModel.hasPlayed.collectAsState()
        val failed by AudiobookProgressStore.failedSaves.collectAsState()
        val saveFailed = AudiobookProgressStore.qualifiedId(book.source, book.id) in failed
        val themeColors by LightThemeController.colors.collectAsState()
        var speedMenuOpen by remember { mutableStateOf(false) }
        var speedMenuAnchor by remember { mutableStateOf(IntRect.Zero) }
        val chapters = embeddedChapters(book)

        LightTheme(colors = themeColors) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(LightThemeTokens.colors.background),
                ) {
                    LightTopBar(
                        // The Back glyph sits left of its asset center. Balance its ink
                        // against the smaller native Settings action.
                        modifier = Modifier.padding(start = 0.25f.gridUnitsAsDp()),
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { goBack() },
                            contentDescription = "Back",
                        ),
                        rightButton = LightBarButton.LightIcon(
                            icon = LightIcons.SETTINGS,
                            sizeUnits = 1.75f,
                            onClick = { openSettings() },
                            contentDescription = "Settings",
                        ),
                    )
                    Box(modifier = Modifier.weight(1f)) {
                        val embeddedIndex = if (chapters.isNotEmpty()) {
                            chapterIndexAt(
                                chapters,
                                (ui.positionMs - partStartMs(book, ui.partIndex.coerceAtLeast(0))).coerceAtLeast(0),
                            )
                        } else {
                            ui.partIndex
                        }
                        PlayerContent(
                            state = if (saveFailed && ui.error == null)
                                ui.copy(error = "Progress not saved. Check storage.") else ui,
                            chapter = chapterTime(book, ui),
                            showSkips = hasPlayed,
                            showChapter = ui.partCount > 1 || chapters.size > 1,
                            chapterIndex = embeddedIndex,
                            chapterCount = if (chapters.isNotEmpty()) chapters.size else ui.partCount,
                            themeColors = themeColors,
                            onBack15 = { viewModel.seekBy(-15_000) },
                            onForward15 = { viewModel.seekBy(15_000) },
                            onTogglePlay = { viewModel.togglePlay() },
                            // Tapping the chapter label opens the same chapters list
                            // as the bottom-bar button.
                            onOpenChapters = { openChapters() },
                            // Seeking a book that isn't loaded would seek whatever
                            // is playing — preview shows the saved position only.
                            onSeekFraction = if (ui.live) viewModel::seekToFraction else { _ -> },
                        )
                    }
                    // The SDK exposes only the whole bar modifier. Keep its native
                    // height and Chapters slot, measuring the central label itself.
                    Box(Modifier.fillMaxWidth().navigationBarsPadding()) {
                        LightBottomBar(
                            items = listOf(
                                null, null,
                                if (book.parts.size > 1 || chapters.size > 1) LightBarButton.LightIcon(
                                    icon = LightIcons.LIST,
                                    onClick = { openChapters() },
                                    contentDescription = "Chapters",
                                ) else null,
                            ),
                        )
                        Box(
                            modifier = Modifier.align(Alignment.CenterStart)
                                .padding(start = 1f.gridUnitsAsDp())
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .size(4f.gridUnitsAsDp())
                                .lightClickable { openBookOptions() },
                            contentAlignment = Alignment.Center,
                        ) {
                            LightIcon(
                                icon = LightIcons.ELLIPSES,
                                size = 1.85f,
                                contentDescription = "More options for ${ui.title}",
                            )
                        }
                        Box(
                            modifier = Modifier.align(Alignment.Center)
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .lightClickable(onClickLabel = "Playback speed") { speedMenuOpen = true },
                            contentAlignment = Alignment.Center,
                        ) {
                            LightText(
                                text = formatSpeed(ui.speed),
                                variant = LightTextVariant.Button,
                                modifier = Modifier.onGloballyPositioned {
                                    speedMenuAnchor = popupAnchorBounds(it)
                                },
                            )
                        }
                    }
                }
            }
            if (speedMenuOpen && speedMenuAnchor != IntRect.Zero) {
                PlaybackSpeedMenu(
                    anchorBounds = speedMenuAnchor,
                    selectedSpeed = ui.speed,
                    onSelect = { speed ->
                        speedMenuOpen = false
                        viewModel.setSpeed(speed)
                    },
                    onDismiss = { speedMenuOpen = false },
                )
            }
        }
    }

    private fun openBookOptions() {
        navigateTo(screenFactory = {
            BookOptionsScreen(it, book, onClearProgress = { viewModel.clearBookProgress() })
        }) { result ->
            when (result) {
                BookOptionsResult.DetailsSaved -> viewModel.refreshDisplayedMetadata()
                BookOptionsResult.ClearedProgress -> viewModel.showClearedProgress()
                BookOptionsResult.MarkedFinished -> Unit
            }
        }
    }

    private fun openSettings() {
        navigateTo(screenFactory = { SettingsScreen(it) })
    }

    private fun openChapters() {
        navigateTo(screenFactory = { ChaptersPickerScreen(it, book, viewModel.ui) }) { index ->
            viewModel.jumpToChapter(index)
        }
    }
}

@Composable
private fun PlayerContent(
    state: PlayerUiState,
    chapter: ChapterTime?,
    showSkips: Boolean,
    showChapter: Boolean,
    chapterIndex: Int,
    chapterCount: Int,
    themeColors: com.thelightphone.sdk.ui.LightColors,
    onBack15: () -> Unit,
    onForward15: () -> Unit,
    onTogglePlay: () -> Unit,
    onOpenChapters: () -> Unit,
    onSeekFraction: (Float) -> Unit,
) {
    val position = chapter?.positionMs ?: state.positionMs
    val duration = chapter?.durationMs ?: state.durationMs
    val progress = if (duration > 0) {
        position.toFloat() / duration
    } else {
        0f
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 1f.gridUnitsAsDp())
            .padding(bottom = 2.25f.gridUnitsAsDp()),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                LightText(
                    text = state.title,
                    variant = LightTextVariant.Heading,
                    align = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                )
                state.author?.takeIf { it.isNotBlank() }?.let { author ->
                    LightText(
                        text = author,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        variant = LightTextVariant.Copy,
                        align = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 0.25f.gridUnitsAsDp()),
                    )
                }
                if (showChapter) {
                    Box(
                        modifier = Modifier.fillMaxWidth()
                            .sizeIn(minHeight = 48.dp)
                            .lightClickable(onClick = onOpenChapters),
                        contentAlignment = Alignment.Center,
                    ) {
                        LightText(
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            text = chapterLabel(chapterIndex, chapterCount),
                            variant = LightTextVariant.Detail,
                            align = TextAlign.Center,
                        )
                    }
                }
            }
        }

        state.error?.let { error ->
            LightText(
                text = error,
                variant = LightTextVariant.Fine,
                align = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
            )
        }

        LightTouchableProgressBar(
            colors = themeColors,
            progress = progress,
            onValueChange = onSeekFraction,
        )
        // Move only the noninteractive labels into the track’s built-in clearance.
        val timeOffset = Modifier.offset(y = -0.25f.gridUnitsAsDp())
        // Chapter timestamps retain their source values. The center estimate
        // is chapter-scoped; the quieter second line is book-scoped.
        Row(
            modifier = timeOffset.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                LightText(text = formatTime(position), variant = LightTextVariant.Detail)
            }
            Box(modifier = Modifier.weight(2f), contentAlignment = Alignment.Center) {
                LightText(
                    text = formatRemainingListeningTime(duration, position, state.speed)?.let { "$it left" }.orEmpty(),
                    variant = LightTextVariant.Fine,
                    align = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                LightText(text = formatTime(duration), variant = LightTextVariant.Detail)
            }
        }
        // An empty native text line reserves the same height at the current font scale.
        val remainingInBook = if (showChapter) {
            formatRemainingListeningTime(state.durationMs, state.positionMs, state.speed)
        } else null
        LightText(
            text = remainingInBook?.let { "$it left in book" }.orEmpty(),
            variant = LightTextVariant.Detail,
            align = TextAlign.Center,
            maxLines = 1,
            modifier = timeOffset.fillMaxWidth().padding(top = 0.25f.gridUnitsAsDp()),
        )

        val transportGap = 1.25f
        // Skip controls are hidden until this book has been played once in this
        // session; after that they stay visible, paused or not.
        if (showSkips) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = transportGap.gridUnitsAsDp()),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TransportButton(LightIcons.SKIP_BACKWARD_FIFTEEN, "Back 15", onBack15)
                TransportButton(
                    if (state.playing) LightIcons.PAUSE else LightIcons.PLAY,
                    if (state.playing) "Pause" else "Play",
                    onTogglePlay,
                )
                TransportButton(LightIcons.SKIP_FORWARD_FIFTEEN, "Forward 15", onForward15)
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = transportGap.gridUnitsAsDp()),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TransportButton(LightIcons.PLAY, "Play", onTogglePlay)
            }
        }
    }
}

@Composable
private fun TransportButton(
    icon: com.thelightphone.sdk.ui.LightIconConfiguration,
    description: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .lightClickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        LightIcon(icon = icon, size = 3f, contentDescription = description)
    }
}

/** The current chapter's start, duration, and position within it. */
private data class ChapterTime(val startMs: Long, val durationMs: Long, val positionMs: Long)

/** The part the book's saved position falls in (part 0 for single-file books). */
private fun savedPartIndex(book: Audiobook): Int =
    book.parts.indices.lastOrNull { partStartMs(book, it) <= book.positionMilliseconds } ?: 0

/**
 * Maps the book-global playback state onto the current chapter, so the player
 * shows chapter-scoped time and progress. Embedded chapters (single-file
 * books) scope to the chapter containing the position; folder books scope to
 * the current part. Returns null (full-book values) when the book has no part
 * durations — e.g. single-file books without embedded chapters.
 */
private fun chapterTime(
    book: Audiobook,
    state: PlayerUiState,
): ChapterTime? {
    val index = state.partIndex.coerceAtLeast(0)
    val part = book.parts.getOrNull(index) ?: return null
    val start = partStartMs(book, index)
    val chapters = part.chapters
    if (chapters.isNotEmpty()) {
        val positionInPart = (state.positionMs - start).coerceAtLeast(0)
        val current = chapters.firstOrNull { positionInPart < it.endMs } ?: chapters.last()
        val duration = (current.endMs - current.startMs).coerceAtLeast(0)
        return ChapterTime(
            startMs = start + current.startMs,
            durationMs = duration,
            positionMs = (positionInPart - current.startMs).coerceIn(0, duration),
        )
    }
    val duration = part.durationMilliseconds
    if (duration <= 0) return null
    return ChapterTime(
        startMs = start,
        durationMs = duration,
        positionMs = (state.positionMs - start).coerceIn(0, duration),
    )
}
