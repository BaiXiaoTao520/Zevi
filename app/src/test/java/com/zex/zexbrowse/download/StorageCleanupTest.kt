package com.zex.zexbrowse.download

import com.zex.zexbrowse.util.clearStorageDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageCleanupTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun clearsInactiveFilesAndMeasuresTheActiveTarget() = runBlocking {
        val directory = temp.newFolder().canonicalFile
        val active = directory.resolve("active").apply { writeText("abc") }
        val inactive = directory.resolve("inactive").apply { writeText("remove") }
        val claimed = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val worker = launch {
            InternalDownloadFiles.whileUsing(active) {
                claimed.complete(Unit)
                finished.await()
            }
        }
        try {
            claimed.await()
            val result = InternalDownloadFiles.mutex.withLock {
                clearStorageDirectory(directory, InternalDownloadFiles.activeTargets().map { it.name }.toSet()) { throw it }
            }
            assertTrue(result.success)
            assertEquals(3L, result.remainingBytes)
            assertEquals("abc", active.readText())
            assertFalse(inactive.exists())
        } finally {
            finished.complete(Unit)
            worker.join()
        }
        val result = InternalDownloadFiles.mutex.withLock {
            clearStorageDirectory(directory, InternalDownloadFiles.activeTargets().map { it.name }.toSet()) { throw it }
        }
        assertTrue(result.success)
        assertEquals(0L, result.remainingBytes)
        assertFalse(active.exists())
    }

    @Test fun reportsAnUnreadableDirectoryWithoutClaimingZeroBytes() {
        val invalidDirectory = temp.newFile()
        val failures = mutableListOf<Exception>()
        val result = clearStorageDirectory(invalidDirectory) { failures.add(it) }
        assertFalse(result.success)
        assertNull(result.remainingBytes)
        assertTrue(failures.isNotEmpty())
    }
}
