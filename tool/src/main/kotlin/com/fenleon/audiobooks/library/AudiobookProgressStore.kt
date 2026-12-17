package com.fenleon.audiobooks.library

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

private const val FILE_NAME = "progress.json"

data class AudiobookProgress(
    val positionMilliseconds: Long = 0,
    val durationMilliseconds: Long = 0,
    val playbackSpeed: Float = 1f,
    val completed: Boolean = false,
    val lastPlayedAtMilliseconds: Long = 0,
    val lastUpdatedAtMilliseconds: Long = 0,
    val playbackReference: String = "",
    val title: String = "",
    val author: String = "",
)

/** Keep the usual 30-second window, capped at 5% for short recordings. */
internal fun nearBookEnd(position: Long, duration: Long): Boolean =
    duration > 0 && position >= duration - minOf(30_000L, duration / 20)

// Absent legacy fields keep their defaults. Never coerce a corrupt field to
// a default and then write that default back while saving another book.
internal fun decodeProgress(field: (String) -> Any?): AudiobookProgress {
    fun invalid(name: String): Nothing = throw IOException("Invalid progress field: $name")
    fun millis(name: String): Long = when (val value = field(name)) {
        null -> 0L
        is Int, is Long -> (value as Number).toLong().takeIf { it >= 0 } ?: invalid(name)
        else -> invalid(name)
    }
    fun text(name: String): String = when (val value = field(name)) {
        null -> ""
        is String -> value
        else -> invalid(name)
    }
    val speed = field("speed") ?: 1f
    val completed = field("completed") ?: false
    return AudiobookProgress(
        positionMilliseconds = millis("position"),
        durationMilliseconds = millis("duration"),
        playbackSpeed = (speed as? Number)?.toFloat()?.takeIf { it.isFinite() && it > 0 }
            ?: invalid("speed"),
        completed = completed as? Boolean ?: invalid("completed"),
        lastPlayedAtMilliseconds = millis("lastPlayed"),
        lastUpdatedAtMilliseconds = millis("updated"),
        playbackReference = text("reference"),
        title = text("title"),
        author = text("author"),
    )
}

/** Keep the independent finished flag sticky on ordinary playback saves. */
internal fun completedAfterPlayback(previouslyFinished: Boolean, reachedEnd: Boolean): Boolean =
    previouslyFinished || reachedEnd

/** Manual completion changes only completed/time, never the listening position. */
internal fun AudiobookProgress.withManualCompletion(updatedAt: Long): AudiobookProgress =
    copy(completed = true, lastUpdatedAtMilliseconds = updatedAt)

/** Reset only listening state, not metadata, history, duration or playback speed. */
internal fun AudiobookProgress.withClearedListeningProgress(nowMillis: Long): AudiobookProgress =
    copy(positionMilliseconds = 0L, completed = false, lastUpdatedAtMilliseconds = nowMillis)

/** Reject writes scheduled against a pre-clear snapshot. */
internal fun isStaleProgressSave(expectedGeneration: Long, actualGeneration: Long): Boolean =
    expectedGeneration != actualGeneration

/** Timestamp must advance even when two play events occur in the same millisecond. */
internal fun nextPlaybackTimestamp(now: Long, previousMax: Long): Long =
    if (previousMax >= now && previousMax < Long.MAX_VALUE) previousMax + 1L
    else maxOf(now, previousMax)

/** A playback start does not mark Finished or alter listening position. */
internal fun AudiobookProgress.withPlaybackStarted(timestamp: Long): AudiobookProgress =
    copy(lastPlayedAtMilliseconds = timestamp)

/** Commit only after a complete, synced write. Never unlink the previous file. */
internal fun replaceProgressFile(file: File, text: String) {
    val temp = File(file.parentFile, "${file.name}.tmp")
    // The store lock gives us exclusive use of this sibling. A regular file may
    // remain after a crash. Never follow links or remove a directory on failure.
    if (!temp.createNewFile() && !Files.isRegularFile(temp.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Progress temporary file unavailable")
    }
    try {
        FileOutputStream(temp).use {
            it.write(text.toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temp.delete()
    }
}

/** Durable, source-independent progress and ordering metadata. */
object AudiobookProgressStore {
    private val changes = MutableStateFlow(0L)
    val playbackChanges: StateFlow<Long> get() = changes
    private val failed = MutableStateFlow<Set<String>>(emptySet())
    val failedSaves: StateFlow<Set<String>> get() = failed
    private val pendingStarts = mutableMapOf<String, Long>()
    private lateinit var filesDir: File
    private var cache: Map<String, AudiobookProgress>? = null
    // Main-thread snapshots must never wait for a writer doing file sync.
    private val progressGenerations = ConcurrentHashMap<String, Long>()

    fun init(filesDir: File) {
        this.filesDir = filesDir
    }

    internal fun qualifiedId(source: AudiobookSource, id: String): String = "${source.name}:$id"

    private fun storeFile() = File(filesDir, FILE_NAME)

    // Reads can display the last known state. A mutation must never replace an
    // existing unreadable store with an empty map, even after a failed first read.
    private fun readEntries(): Map<String, AudiobookProgress> {
        val file = storeFile()
        if (Files.notExists(file.toPath())) return emptyMap()
        val root = readJson(file) ?: throw IOException("Unreadable progress store")
        return buildMap {
            root.keys().forEach { key ->
                val o = root.optJSONObject(key) ?: throw IOException("Invalid progress record")
                put(key, decodeProgress(o::opt))
            }
        }
    }

    private fun persist(entries: Map<String, AudiobookProgress>) {
        val root = JSONObject()
        entries.forEach { (key, progress) ->
            root.put(
                key,
                JSONObject()
                    .put("position", progress.positionMilliseconds)
                    .put("duration", progress.durationMilliseconds)
                    .put("speed", progress.playbackSpeed.toDouble())
                    .put("completed", progress.completed)
                    .put("lastPlayed", progress.lastPlayedAtMilliseconds)
                    .put("updated", progress.lastUpdatedAtMilliseconds)
                    .put("reference", progress.playbackReference)
                    .put("title", progress.title)
                    .put("author", progress.author),
            )
        }
        replaceProgressFile(storeFile(), root.toString())
    }

    @Synchronized
    fun read(source: AudiobookSource, id: String): AudiobookProgress {
        val key = qualifiedId(source, id)
        val entries = cache ?: try {
            readEntries().also { cache = it }
        } catch (_: IOException) {
            failed.value += key
            return AudiobookProgress()
        }
        return entries[key] ?: AudiobookProgress()
    }

    // All mutations run under the store lock. Publish a fresh snapshot only
    // after the replacement succeeds, including history retried on a checkpoint.
    private fun update(
        key: String,
        playback: Boolean = false,
        transform: Map<String, AudiobookProgress>.(AudiobookProgress) -> AudiobookProgress?,
    ) {
        try {
            val next = readEntries().toMutableMap()
            val old = next[key] ?: AudiobookProgress()
            val entry = next.transform(old)
            if (entry == null) next.remove(key) else next[key] = entry
            persist(next)
            cache = next
        } catch (e: Exception) {
            if (e !is IOException && e !is JSONException && e !is SecurityException) throw e
            if (playback) failed.value += key
            throw IOException("Could not save audiobook progress", e)
        }
        changes.value++
    }

    @Synchronized
    fun markFinished(book: Audiobook) {
        update(qualifiedId(book.source, book.id)) { it.withManualCompletion(System.currentTimeMillis()) }
    }

    fun progressGeneration(source: AudiobookSource, id: String): Long =
        progressGenerations[qualifiedId(source, id)] ?: 0L

    @Synchronized
    fun clearListeningProgress(book: Audiobook) {
        val key = qualifiedId(book.source, book.id)
        val generation = Math.addExact(progressGenerations[key] ?: 0L, 1L)
        update(key) { it.withClearedListeningProgress(System.currentTimeMillis()) }
        progressGenerations[key] = generation
        pendingStarts.remove(key)
        failed.value -= key
    }

    /** Record an observed successful play/resume; a preview never calls this method. */
    @Synchronized
    fun recordPlaybackStarted(book: Audiobook) {
        val key = qualifiedId(book.source, book.id)
        val now = System.currentTimeMillis()
        val pendingMax = pendingStarts.values.maxOrNull() ?: 0L
        pendingStarts[key] = nextPlaybackTimestamp(now, pendingMax)
        update(key, playback = true) { previous ->
            val latest = values.maxOfOrNull { it.lastPlayedAtMilliseconds } ?: 0L
            val timestamp = nextPlaybackTimestamp(pendingStarts.getValue(key), latest)
            pendingStarts[key] = timestamp
            previous.withPlaybackStarted(timestamp)
        }
        pendingStarts.remove(key)
    }

    @Synchronized
    fun clear(source: AudiobookSource, id: String) {
        val key = qualifiedId(source, id)
        update(key) { null }
        pendingStarts.remove(key)
        failed.value -= key
    }

    @Synchronized
    fun saveLocal(
        book: Audiobook,
        positionMilliseconds: Long,
        durationMilliseconds: Long,
        playbackSpeed: Float,
        expectedGeneration: Long = progressGeneration(book.source, book.id),
    ) {
        if (isStaleProgressSave(expectedGeneration,
                progressGeneration(book.source, book.id))) return
        val key = qualifiedId(book.source, book.id)
        update(key, playback = true) { previous ->
            val existing = pendingStarts[key]?.let { previous.withPlaybackStarted(it) } ?: previous
            val duration = durationMilliseconds.coerceAtLeast(0)
            var position = positionMilliseconds.coerceAtLeast(0)
            val reachedEnd = nearBookEnd(position, duration) &&
                (book.parts.size <= 1 || book.parts.all { it.durationMilliseconds > 0 })
            val completed = completedAfterPlayback(existing.completed, reachedEnd)
            // Automatic near-end completion snaps to the duration, while a
            // manually finished book keeps the actual listening position.
            if (reachedEnd) position = duration
            existing.copy(
                positionMilliseconds = position,
                durationMilliseconds = duration.takeIf { it > 0 } ?: existing.durationMilliseconds,
                playbackSpeed = playbackSpeed.takeIf { it > 0 } ?: existing.playbackSpeed,
                completed = completed,
                lastUpdatedAtMilliseconds = System.currentTimeMillis(),
                playbackReference = book.playbackReference,
                title = book.title,
                author = book.author,
            )
        }
        pendingStarts.remove(key)
        failed.value -= key
    }
}
