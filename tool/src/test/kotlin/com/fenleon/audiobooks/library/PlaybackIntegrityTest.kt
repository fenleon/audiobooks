package com.fenleon.audiobooks.library

import com.fenleon.audiobooks.matchesBookQueue
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class PlaybackIntegrityTest {
    private val parts = listOf("one", "two")

    @Test fun emptyControllerIsNotAFirstPartCheckpoint() {
        assertFalse(matchesBookQueue(parts, emptyList(), -1))
        assertFalse(matchesBookQueue(parts, emptyList(), 0))
        assertFalse(matchesBookQueue(parts, parts, -1))
        assertFalse(matchesBookQueue(parts, parts, 2))
    }

    @Test fun onlyMatchingBookInOriginalOrderCanResume() {
        assertFalse(matchesBookQueue(parts, parts.reversed(), 1))
        assertFalse(matchesBookQueue(parts, listOf("other", "two"), 1))
        assertTrue(matchesBookQueue(parts, parts, 1))
    }

    @Test fun generationSnapshotDoesNotWaitForWriterMonitor() {
        val store = AudiobookProgressStore
        val read = FutureTask { store.progressGeneration(AudiobookSource.Local, "reader") }
        synchronized(store) {
            Thread(read).start()
            assertEquals(0L, read.get(2, TimeUnit.SECONDS))
        }
    }

    @Test fun shortRecordingsDoNotFinishOnOpeningOrAtOneSecond() {
        assertFalse(nearBookEnd(0, 30_000))
        assertFalse(nearBookEnd(1_000, 25_000))
        assertFalse(nearBookEnd(23_749, 25_000))
        assertTrue(nearBookEnd(23_750, 25_000))
        assertTrue(nearBookEnd(1, 1))
        assertFalse(nearBookEnd(0, 1))
    }

    @Test fun longerBooksRetainThirtySecondWindow() {
        assertFalse(nearBookEnd(869_999, 900_000))
        assertTrue(nearBookEnd(870_000, 900_000))
        assertTrue(nearBookEnd(900_001, 900_000))
    }

    @Test fun missingPartCannotSupplyWholeBookEnd() {
        for (parts in listOf(listOf(50_000L, 0L), listOf(-1L, 50_000L))) {
            assertEquals(0L, wholeBookDuration(parts))
            assertFalse(nearBookEnd(50_000, wholeBookDuration(parts)))
        }
        assertEquals(125_000L, wholeBookDuration(listOf(50_000, 75_000)))
    }

    @Test fun missingLegacyFieldsAndNumericValuesRoundTrip() {
        assertEquals(AudiobookProgress(), decodeProgress { null })
        val fields = mapOf("position" to 123, "duration" to 4_000_000_000L,
            "speed" to 1.25, "completed" to true, "title" to "Book")
        assertEquals(AudiobookProgress(123, 4_000_000_000L, 1.25f, true, title = "Book"),
            decodeProgress(fields::get))
    }

    @Test fun malformedPresentFieldsCannotSilentlyBecomeDefaults() {
        for ((name, value) in listOf("position" to "bad", "duration" to -1,
            "position" to 0.5, "completed" to "false", "speed" to Double.NaN,
            "speed" to 0, "updated" to true, "lastPlayed" to Any(),
            "author" to 7, "reference" to false, "title" to listOf("name"))) {
            val error = runCatching { decodeProgress { if (it == name) value else null } }.exceptionOrNull()
            assertTrue(name, error is IOException)
        }
    }
}
