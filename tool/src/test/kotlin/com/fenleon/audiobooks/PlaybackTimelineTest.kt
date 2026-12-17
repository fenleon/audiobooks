package com.fenleon.audiobooks

import com.fenleon.audiobooks.library.Audiobook
import com.fenleon.audiobooks.library.AudiobookPart
import com.fenleon.audiobooks.library.AudiobookSource
import com.fenleon.audiobooks.library.chapters.Mp4ChapterParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class PlaybackTimelineTest {
    @Test fun embeddedChapterBoundariesUseTheFullMovieTimeline() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/chapters/chapters.m4b"))
            .use { it.readBytes() }
        val duration = assertNotNull(Mp4ChapterParser.movieDurationMs(bytes.inputStream()))
        assertEquals(90_000L, duration)
        val chapters = Mp4ChapterParser.parse(bytes.inputStream(), duration)
        assertEquals(3, chapters.size)
        for (index in 1..2) {
            val boundary = index * 30_000L
            assertEquals(index - 1, chapterIndexAt(chapters, boundary - 1))
            assertEquals(index, chapterIndexAt(chapters, boundary))
            assertEquals(boundary, chapters[chapterIndexAt(chapters, boundary + 45)].startMs)
        }
    }

    @Test fun multipartOffsetsKeepMillisecondPrecisionAcrossBothFileBoundaries() {
        val book = Audiobook(
            id = "folder:test", source = AudiobookSource.Local, title = "Fixture",
            playbackReference = "a", durationMilliseconds = 300_000L,
            parts = listOf(AudiobookPart("a", 90_123L), AudiobookPart("b", 99_456L),
                AudiobookPart("c", 110_421L)),
        )
        assertEquals(0L, partStartMs(book, 0))
        assertEquals(90_123L, partStartMs(book, 1))
        assertEquals(189_579L, partStartMs(book, 2))
        assertEquals(201_924L, partStartMs(book, 2) + 12_345L)
    }
}
