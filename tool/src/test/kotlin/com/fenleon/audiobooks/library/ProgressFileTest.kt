package com.fenleon.audiobooks.library

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class ProgressFileTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun blockedWritePreservesOldFileAndAllowsRetry() {
        val file = folder.newFile("progress.json").apply { writeText("previous") }
        val obstacle = folder.newFolder("progress.json.tmp")
        val error = runCatching { replaceProgressFile(file, "new") }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals("previous", file.readText())
        assertTrue(obstacle.delete())
        replaceProgressFile(file, "new")
        assertEquals("new", file.readText())
    }

    @Test fun interruptedTemporaryWriteCanBeReplaced() {
        val file = folder.newFile("progress.json")
        val temp = folder.newFile("progress.json.tmp").apply { writeText("partial") }
        replaceProgressFile(file, "complete")
        assertEquals("complete", file.readText())
        assertFalse(temp.exists())
    }

    @Test fun failedReplacementDoesNotDeleteTheDestination() {
        val target = folder.newFolder("progress.json")
        val error = runCatching { replaceProgressFile(target, "new") }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(target.isDirectory)
        assertFalse(folder.root.resolve("progress.json.tmp").exists())
    }
}
