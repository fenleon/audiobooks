package com.fenleon.audiobooks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fenleon.audiobooks.library.Audiobook
import com.fenleon.audiobooks.library.AudiobookProgressStore
import com.fenleon.audiobooks.library.PlaybackSettingsStore
import com.fenleon.audiobooks.library.LocalBookRepository
import com.thelightphone.sdk.audio.LightAudioPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.fenleon.audiobooks.screens.LibraryScreen
import com.fenleon.audiobooks.screens.PlayerScreen
import com.thelightphone.sdk.SimpleLightScreen

internal fun Audiobook.queueIds(): List<String> =
    parts.map { it.playbackReference }.filter(String::isNotBlank)
        .ifEmpty { listOf(playbackReference) }
        .map { android.net.Uri.fromFile(java.io.File(it)).toString() }

internal fun matchesBookQueue(expected: List<String>, actual: List<String>, index: Int): Boolean =
    index in expected.indices && actual == expected

/** Tracks the loaded audiobook and checkpoints its progress after the Player closes. */
object PlayerSession {
    private var monitorJob: Job? = null
    var monitoredHandle: LightAudioPlayer? = null
        private set

    /** Transfer the single SDK controller between the Player and detached monitoring. */
    fun takeMonitoredHandle(): LightAudioPlayer? {
        monitorJob?.cancel()
        monitorJob = null
        return monitoredHandle.also { monitoredHandle = null }
    }

    fun monitor(book: Audiobook, player: LightAudioPlayer) {
        monitoredHandle = player
        val generation = AudiobookProgressStore.progressGeneration(book.source, book.id)
        val expected = book.queueIds()
        var lastPart = player.currentMediaItemIndex.value
        var lastChapter = chapterIndexAt(book.parts.getOrNull(lastPart)?.chapters.orEmpty(), player.positionMs.value)
        monitorJob = CoroutineScope(Dispatchers.Main).launch {
            var attemptedAt = 0L
            var previousPercent = -1
            var previousPlaying: Boolean? = null
            var wasPlaying = player.isPlaying.value
            combine(player.isPlaying, player.currentMediaItemIndex, player.positionMs, player.queue) {
                playing, index, position, queue ->
                if (matchesBookQueue(expected, queue.map { it.id }, index))
                    Triple(playing, index, position) else null
            }.collect { sample ->
                if (sample == null || loadedBookId != book.id) return@collect
                val (playing, index, withinPart) = sample
                // combine can deliver an older sample after a disk write. Only
                // settle a pause for the item and position the SDK still reports.
                if (index != player.currentMediaItemIndex.value || playing != player.isPlaying.value ||
                    (!playing && withinPart != player.positionMs.value)
                ) return@collect
                if (wasPlaying && !playing && withinPart in 0 until player.durationMs.value) {
                    // A detached controller estimates the pause position. Anchor
                    // the service to the same file-local millisecond we checkpoint.
                    player.seekTo(withinPart)
                }
                wasPlaying = playing
                val chapters = book.parts.getOrNull(index)?.chapters.orEmpty()
                val chapter = chapterIndexAt(chapters, withinPart)
                val boundary = when {
                    lastPart < 0 -> null
                    index > lastPart -> 0L
                    index == lastPart && chapter > lastChapter -> chapters[lastChapter + 1].startMs
                    else -> null
                }
                lastPart = index
                lastChapter = chapter
                if (playing && boundary != null && !PlaybackSettingsStore.autoPlayNext) {
                    // SDK positions arrive in samples. Park at the chapter start
                    // so resuming plays the opening audio of the next chapter.
                    player.pause()
                    player.seekTo(boundary)
                    return@collect
                }
                val position = partStartMs(book, index) + withinPart
                val duration = book.durationMilliseconds
                val percent = if (duration > 0) (position.toDouble() / duration * 100).toInt() else 0
                val now = android.os.SystemClock.elapsedRealtime()
                isPlaying = playing
                if (playing != previousPlaying || percent != previousPercent || now - attemptedAt >= 7000L) {
                    // Keep the same retry cadence during a storage outage. A pause
                    // still triggers an immediate attempt regardless of the timer.
                    attemptedAt = now
                    previousPlaying = playing
                    previousPercent = percent
                    val speed = player.speed
                    try {
                        withContext(Dispatchers.IO) {
                            AudiobookProgressStore.saveLocal(book, position, duration, speed, generation)
                        }
                    } catch (e: java.io.IOException) {
                        android.util.Log.w("Audiobooks", "Could not save detached playback progress", e)
                    }
                }
            }
        }
    }

    /** The book whose queue is loaded on the detached player, or null when idle. */
    var loadedBookId: String? = null

    /** The Library footer follows the controller even if a checkpoint fails. */
    var isPlaying by mutableStateOf(false)

    /** Set when the app is backgrounded while a book is playing: the next time
     *  the app is in the foreground, the screens return to the live Player
     *  (see [settleReopenToPlayer]). Cleared once the live Player is on top. */
    var reopenPending: Boolean = false
}

/**
 * Called from every screen's [com.thelightphone.sdk.LightViewModel.onScreenShow]
 * to return to the live Player after the app came back from the background
 * while a book was playing. Each screen applies one step; the cascade settles
 * on the live Player with exactly one Player screen on the stack:
 * - the playing book's Player settles the reopen (clears [PlayerSession.reopenPending]);
 * - a Player showing any other book pops itself (a stale preview);
 * - sub-screens (Settings, pickers) pop toward the Player underneath them;
 * - the Library (stack bottom) pushes the playing book's Player.
 *
 * @return true when this screen was popped or navigated away from — the caller
 *   must stop any further work (its view model is being destroyed).
 */
suspend fun settleReopenToPlayer(
    screen: SimpleLightScreen<*>,
    book: Audiobook? = null,
): Boolean {
    if (!PlayerSession.reopenPending) return false
    if (book != null && book.id == PlayerSession.loadedBookId) {
        // The live book's Player settles the reopen whether it is playing or
        // paused — a paused book's Player popped forever here, and with
        // reopenPending never cleared every later screen-show popped again
        // (the 2026-09-14 LP3 "stuck screen, taps dead" wedge).
        PlayerSession.reopenPending = false
        return false
    }
    if (book == null && screen is LibraryScreen) {
        val playingBookId = PlayerSession.loadedBookId ?: run {
            PlayerSession.reopenPending = false
            return false
        }
        if (!PlayerSession.isPlaying) {
            // Playback stopped in the background: nothing to return to. Consume
            // the flag — leaving it set pops every screen forever.
            PlayerSession.reopenPending = false
            return false
        }
        val playingBook = LocalBookRepository.refreshedBooks().firstOrNull { it.id == playingBookId } ?: run {
            PlayerSession.reopenPending = false
            return false
        }
        // The pushed Player's own show settles the flag.
        screen.navigateTo(screenFactory = { activity -> PlayerScreen(activity, playingBook) })
        return true
    }
    screen.goBack()
    return true
}
