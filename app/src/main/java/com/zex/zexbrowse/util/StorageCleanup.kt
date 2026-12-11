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

package com.zex.zexbrowse.util

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException

internal data class StorageCleanupResult(val success: Boolean, val remainingBytes: Long?)

internal fun clearStorageDirectory(
    directory: File,
    keepNames: Set<String> = emptySet(),
    delete: Boolean = true,
    onFailure: (Exception) -> Unit
): StorageCleanupResult {
    var success = delete
    fun children(): List<File> = try {
        Files.newDirectoryStream(directory.toPath()).use { entries -> entries.map { it.toFile() } }
    } catch (_: NoSuchFileException) {
        emptyList()
    }
    fun recordFailure(error: Exception) {
        success = false
        onFailure(error)
    }
    if (delete) {
        try {
            children().filterNot { it.name in keepNames }.forEach { file ->
                try {
                    // Do not follow symbolic links, including links to a protected target.
                    Files.walk(file.toPath()).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                    }
                } catch (_: NoSuchFileException) {
                    // A concurrent writer may already have removed the entry. Check again below.
                } catch (error: Exception) {
                    recordFailure(error)
                }
            }
        } catch (error: Exception) {
            recordFailure(error)
        }
    }
    val remaining = try {
        val entries = children()
        if (entries.any { it.name !in keepNames }) success = false
        entries.sumOf { entry ->
            try {
                Files.walk(entry.toPath()).use { paths ->
                    paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.mapToLong { Files.size(it) }.sum()
                }
            } catch (_: NoSuchFileException) {
                0L
            }
        }
    } catch (error: Exception) {
        recordFailure(error)
        null
    }
    return StorageCleanupResult(success, remaining)
}
