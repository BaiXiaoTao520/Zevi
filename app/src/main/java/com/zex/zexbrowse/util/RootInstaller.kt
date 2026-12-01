/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.util

import android.content.Context
import java.io.File
import java.util.zip.ZipFile

/**
 * root 静默安装。
 *
 * 只有用户在设置里显式开启「Root 静默安装」后才会走到这里：
 * 安装过程不经过系统安装器，失败时把 pm 的原始输出带回界面，
 * 便于判断是权限、签名还是包解析的问题。
 */
object RootInstaller {

    /** 暂存目录：应用私有目录 shell 读不到，必须复制到这里 pm 才能装 */
    private const val STAGING_DIR = "/data/local/tmp"

    /** 设备是否真的拿到 root：su 可执行且返回 uid=0 */
    fun hasRoot(): Boolean = runCatching {
        val process = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor() == 0 && output.contains("uid=0")
    }.getOrDefault(false)

    /**
     * 安装一个 APK 家族的文件。
     *
     * - `.apk`：`pm install`
     * - `.apks` / `.xapk` / `.apkm`：先解出里面的 apk，再 `pm install-multiple`
     *
     * 任何一步失败都会抛异常，由调用方提示「安装失败」。
     */
    fun install(context: Context, file: File): Result<Unit> = runCatching {
        check(file.exists()) { "安装文件不存在" }
        if (file.name.endsWith(".apk", ignoreCase = true)) {
            installSingle(file)
        } else {
            installBundle(context, file)
        }
    }

    private fun installSingle(file: File) {
        val remote = "$STAGING_DIR/zevi_${System.currentTimeMillis()}.apk"
        copyToStaging(file, remote)
        try {
            val output = shell("pm install -r -t \"$remote\"")
            check(output.contains("Success")) { output.trim().ifBlank { "安装失败" } }
        } finally {
            shell("rm -f \"$remote\"")
        }
    }

    private fun installBundle(context: Context, bundle: File) {
        val workDir = File(context.cacheDir, "apks_${System.currentTimeMillis()}")
        workDir.mkdirs()
        val extracted = mutableListOf<File>()
        try {
            ZipFile(bundle).use { zip ->
                zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
                    .forEach { entry ->
                        val target = File(workDir, File(entry.name).name)
                        zip.getInputStream(entry).use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        }
                        extracted += target
                    }
            }
            check(extracted.isNotEmpty()) { "安装包内没有 APK" }
            val remotes = extracted.mapIndexed { index, apk ->
                val remote = "$STAGING_DIR/zevi_${System.currentTimeMillis()}_$index.apk"
                copyToStaging(apk, remote)
                remote
            }
            val quoted = remotes.joinToString(" ") { "\"$it\"" }
            try {
                val output = shell("pm install-multiple -r -t $quoted")
                check(output.contains("Success")) { output.trim().ifBlank { "安装失败" } }
            } finally {
                shell("rm -f $quoted")
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    /** 复制到暂存目录：su 以 root 身份运行，才能读到应用私有目录里的文件 */
    private fun copyToStaging(source: File, remote: String) {
        val output = shell("cp \"${source.absolutePath}\" \"$remote\" && chmod 644 \"$remote\" && echo __OK__")
        check(output.contains("__OK__")) { output.trim().ifBlank { "复制安装文件失败" } }
    }

    private fun shell(command: String): String = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        output
    }.getOrDefault("")
}
