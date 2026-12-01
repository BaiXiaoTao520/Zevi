/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.download

import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Coordinates storage cleanup with scheduling and workers that still hold their targets. */
internal object InternalDownloadFiles {
    val mutex = Mutex()
    private val inUse = mutableMapOf<File, Int>()

    // Read only while holding mutex so new workers cannot claim a target during cleanup.
    fun activeTargets(): Set<File> = inUse.keys.toSet()

    suspend fun <T> whileUsing(target: File, block: suspend () -> T): T {
        mutex.withLock { inUse[target] = (inUse[target] ?: 0) + 1 }
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    val count = inUse.getValue(target)
                    if (count == 1) inUse.remove(target) else inUse[target] = count - 1
                }
            }
        }
    }
}
