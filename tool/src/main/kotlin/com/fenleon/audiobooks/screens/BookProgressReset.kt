package com.fenleon.audiobooks.screens

import android.net.Uri
import com.fenleon.audiobooks.PlayerSession
import com.fenleon.audiobooks.library.Audiobook
import com.fenleon.audiobooks.library.AudiobookProgressStore
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioPlayback
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioUsage
import com.thelightphone.sdk.audio.LightPlayerSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.File

internal suspend fun clearStoredProgress(book: Audiobook) {
    withContext(Dispatchers.IO) { AudiobookProgressStore.clearListeningProgress(book) }
}

/** The file already contains zero. Retrying the storage operation would be misleading. */
internal class QueueResetFailed(cause: Exception) : IOException("Playback reset unconfirmed", cause)

internal suspend fun commitAndReset(
    commit: suspend () -> Unit,
    reset: suspend () -> Unit,
    invalidate: () -> Unit,
    timeoutMs: Long = 4_000L,
) = withContext(NonCancellable) {
    commit()
    try {
        if (withTimeoutOrNull(timeoutMs) { reset() } == null) {
            throw IOException("Timed out waiting for playback reset")
        }
    } catch (e: Exception) {
        invalidate()
        throw QueueResetFailed(e)
    }
}

/** Reset only a queue that the audiobook tool knows belongs to the selected book. */
internal suspend fun clearLoadedProgress(player: LightAudioPlayer, book: Audiobook) {
    if (!withTimeout(4_000L) { player.awaitReady() } ||
        player.currentMediaItemIndex.value < 0) {
        throw IOException("Audiobook queue is not available for reset")
    }
    val expected = book.parts.map { it.playbackReference }
        .filter(String::isNotBlank)
        .ifEmpty { listOf(book.playbackReference) }
        .map { Uri.fromFile(File(it)).toString() }
    if (player.queue.value.map { it.id } != expected) {
        throw IOException("Loaded audio queue does not belong to the selected audiobook")
    }
    // A failed write must leave the queue at its live position. Once committed,
    // the store generation rejects checkpoints queued before the reset.
    commitAndReset(
        commit = { clearStoredProgress(book) },
        reset = {
            if (player.queue.value.map { it.id } != expected) throw IOException("Audio queue changed")
            player.pause()
            player.seekToDefaultPosition(0)
            player.seekTo(0L)
            combine(player.isPlaying, player.currentMediaItemIndex, player.positionMs) {
                playing, index, position -> !playing && index == 0 && position == 0L
            }.first { it }
        },
        invalidate = {
            // Do not touch a different book if the queue changed while writing.
            if (PlayerSession.loadedBookId == book.id) {
                PlayerSession.loadedBookId = null
                PlayerSession.isPlaying = false
                PlayerSession.reopenPending = false
                if (player.queue.value.map { it.id } == expected) {
                    runCatching { player.setMediaQueue(emptyList()) }
                }
            }
        },
    )
    PlayerSession.isPlaying = false
}

/** Library may own a screen but not the live detached playback handle. */
internal suspend fun clearProgressFromLibrary(audio: LightAudio, book: Audiobook) {
    if (PlayerSession.loadedBookId != book.id) {
        clearStoredProgress(book)
        return
    }
    // Keep the existing monitor attached on write failure so Cancel can
    // return to normal playback and checkpointing without a reconnect.
    val monitored = PlayerSession.monitoredHandle
    val handle = monitored ?: audio.newPlayer(
        LightPlayerSpec(usage = LightAudioUsage.Speech, playback = LightAudioPlayback.Detached),
    )
    try {
        clearLoadedProgress(handle, book)
    } catch (e: QueueResetFailed) {
        if (PlayerSession.monitoredHandle === handle) PlayerSession.takeMonitoredHandle()?.release()
        throw e
    } finally {
        if (monitored == null) handle.release()
    }
    if (PlayerSession.monitoredHandle === handle) {
        PlayerSession.takeMonitoredHandle()?.release()
    }
}
