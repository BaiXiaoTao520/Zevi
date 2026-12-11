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

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File

internal object DownloadTarget {
    fun isValidName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." &&
            '/' !in name && '\\' !in name && '\u0000' !in name

    fun create(directory: File, name: String): File {
        require(isValidName(name)) { "Invalid download filename" }
        return checkedFile(directory, File(directory, name))
    }

    /** Delete a download source, reporting success only when the file or provider confirms it. */
    fun delete(context: Context, target: Uri): Boolean = when (target.scheme) {
        "file" -> checkedFile(File(context.filesDir, "downloads"), File(target.path.orEmpty())).delete()
        "content" -> {
            val resolver = context.contentResolver
            try {
                DocumentsContract.deleteDocument(resolver, target)
            } catch (_: Exception) {
                resolver.delete(target, null, null) > 0
            }
        }
        else -> false
    }

    // Saved URIs may have been created by an older version. Resolve symlinks and
    // require a direct child so they cannot read, overwrite or delete other files.
    fun checkedFile(directory: File, target: File): File {
        val canonicalDirectory = directory.canonicalFile
        val canonicalTarget = target.canonicalFile
        require(canonicalTarget.parentFile == canonicalDirectory) { "Invalid download target" }
        return canonicalTarget
    }
}
