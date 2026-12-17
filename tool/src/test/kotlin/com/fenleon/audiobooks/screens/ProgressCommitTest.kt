package com.fenleon.audiobooks.screens

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ProgressCommitTest {
    @Test fun failedCommitDoesNotTouchPlayback() = runBlocking {
        val failure = IOException("write failed")
        val result = runCatching {
            commitAndReset({ throw failure }, { fail("reset") }, { fail("invalidate") })
        }
        assertEquals(IOException::class.java, result.exceptionOrNull()?.javaClass)
        assertEquals(failure.message, result.exceptionOrNull()?.message)
    }

    @Test fun timeoutAfterCommitInvalidatesTheQueueOnce() = runBlocking {
        val events = mutableListOf<String>()
        val result = runCatching {
            commitAndReset(
                commit = { events.add("commit") },
                reset = { events.add("reset"); awaitCancellation() },
                invalidate = { events.add("invalidate") },
                timeoutMs = 100,
            )
        }
        assertTrue(result.exceptionOrNull() is QueueResetFailed)
        assertEquals(listOf("commit", "reset", "invalidate"), events)
    }

    @Test fun successfulResetDoesNotInvalidateTheQueue() = runBlocking {
        val events = mutableListOf<String>()
        commitAndReset({ events.add("commit") }, { events.add("reset") }, { fail("invalidate") })
        assertEquals(listOf("commit", "reset"), events)
    }
}
