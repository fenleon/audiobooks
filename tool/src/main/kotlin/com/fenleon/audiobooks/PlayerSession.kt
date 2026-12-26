package com.fenleon.audiobooks

import com.fenleon.audiobooks.library.Audiobook
import com.fenleon.audiobooks.library.LocalBookRepository
import com.fenleon.audiobooks.screens.LibraryScreen
import com.fenleon.audiobooks.screens.PlayerScreen
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioPlayback
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioUsage
import com.thelightphone.sdk.audio.LightPlayerSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Process-level record of what the tool's detached player is doing, surviving
 * Player-screen teardown (the screen's player handle is released when the user
 * leaves, but playback continues in the SDK's service).
 *
 * Died with the process? Then playback died too — detached audio lives in the
 * tool's process. Nothing here is authoritative; it only lets the screens know
 * what the last Player session was doing.
 */
object PlayerSession {
    /** The book whose queue is loaded on the detached player, or null when idle. */
    var loadedBookId: String? = null

    /** Last known play state, kept fresh by the Player screen while it is open. */
    var isPlaying: Boolean = false

    /** Set when the app is backgrounded while a book is playing: the next time
     *  the app is in the foreground, the screens return to the live Player
     *  (see [settleReopenToPlayer]). Cleared once the live Player is on top. */
    var reopenPending: Boolean = false

    /**
     * The one detached player handle this process holds; the SDK refuses a
     * second `newPlayer` while it is open. Recorded here as well as on the
     * Player's view model because a view model is cleared only when its screen
     * is popped: if the activity is destroyed any other way, the view model
     * never releases its handle, and every later Player was refused, leaving
     * all of its controls dead until the phone restarted.
     */
    var activeHandle: LightAudioPlayer? = null

    /**
     * Set whenever the app goes to the background. A detached controller can
     * disconnect without the SDK reporting it (its handle stays Ready), so the
     * next Player action reconnects instead of trusting the old handle.
     */
    var handleStale: Boolean = false

    /** Active sleep timer in minutes, or null when off. */
    private val _sleepTimerMinutes = MutableStateFlow<Int?>(null)
    val sleepTimerMinutes: StateFlow<Int?> = _sleepTimerMinutes.asStateFlow()

    private var sleepTimerJob: Job? = null
    private var audio: LightAudio? = null
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Releases [handle] (disconnects only; detached playback continues). */
    fun releaseHandle(handle: LightAudioPlayer) {
        runCatching { handle.release() }
        if (activeHandle === handle) activeHandle = null
    }

    /** Starts a sleep timer for [minutes], or cancels it when null. [audio]
     *  lets the timer connect its own handle if the Player screen is gone. */
    fun setSleepTimer(minutes: Int?, audio: LightAudio? = null) {
        if (audio != null) this.audio = audio
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _sleepTimerMinutes.value = minutes
        if (minutes == null) return
        sleepTimerJob = timerScope.launch {
            delay(minutes * 60_000L)
            pauseForSleepTimer()
            _sleepTimerMinutes.value = null
        }
    }

    private suspend fun pauseForSleepTimer() {
        val direct = activeHandle?.takeIf { !handleStale }
        if (direct != null) {
            runCatching { direct.pause() }
        } else {
            // Backgrounded or Player popped: a fresh handle reconnects to the
            // live session (a stale one may silently drop the pause command).
            activeHandle?.let { releaseHandle(it) }
            val factory = audio ?: return
            val p = runCatching {
                factory.newPlayer(
                    LightPlayerSpec(usage = LightAudioUsage.Speech, playback = LightAudioPlayback.Detached),
                )
            }.getOrNull() ?: return
            activeHandle = p
            if (runCatching { withTimeoutOrNull(3_000L) { p.awaitReady() } }.getOrNull() == true) {
                runCatching { p.pause() }
                delay(200L)
            }
            releaseHandle(p)
        }
        isPlaying = false
    }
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
