/*
 * Copyright 2026 Zevi contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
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
