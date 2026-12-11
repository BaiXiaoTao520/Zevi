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

import android.content.Context
import android.content.res.Resources
import android.os.Build
import com.android.bundle.Devices.DeviceSpec
import com.android.bundle.Devices.SdkRuntime
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.io.path.createTempDirectory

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
     * - APK 归档：只解出一个独立 APK，或按 toc.pb 选择一组匹配设备的 APK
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

    private fun installSingle(file: File) = stageAndInstall(listOf(file))

    private fun installBundle(context: Context, bundle: File) {
        val workDir = createTempDirectory(context.cacheDir.toPath(), "apks_").toFile()
        try {
            val extracted = ZipFile(bundle).use { zip ->
                val config = context.resources.configuration
                val locales = Resources.getSystem().configuration.locales
                val device = DeviceSpec.newBuilder()
                    .setSdkVersion(Build.VERSION.SDK_INT)
                    .setCodename(Build.VERSION.CODENAME)
                    .addAllSupportedAbis(Build.SUPPORTED_ABIS.toList())
                    .setScreenDensity(config.densityDpi)
                    .addAllSupportedLocales((0 until locales.size()).map { locales[it].toLanguageTag() })
                    .setSdkRuntime(SdkRuntime.getDefaultInstance())
                    .addAllDeviceFeatures(context.packageManager.systemAvailableFeatures.mapNotNull { it.name })
                    .build()
                selectInstallEntries(zip, device).mapIndexed { index, entry ->
                    File(workDir, "$index.apk").also { target ->
                        zip.getInputStream(entry).use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                }
            }
            stageAndInstall(extracted)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun stageAndInstall(apks: List<File>) {
        val prefix = "$STAGING_DIR/zevi_${UUID.randomUUID()}"
        val remotes = mutableListOf<String>()
        try {
            apks.forEachIndexed { index, apk ->
                val remote = shellArgument("${prefix}_$index.apk")
                remotes += remote
                copyToStaging(apk, remote)
            }
            val action = if (apks.size == 1) "install" else "install-multiple"
            val output = shell("pm $action -r -t ${remotes.joinToString(" ")}")
            check(output.lineSequence().any { it.trim() == "Success" }) { output.trim().ifBlank { "安装失败" } }
        } finally {
            if (remotes.isNotEmpty()) shell("rm -f ${remotes.joinToString(" ")}")
        }
    }

    /** 复制到暂存目录：su 以 root 身份运行，才能读到应用私有目录里的文件 */
    private fun copyToStaging(source: File, remoteArgument: String) {
        val output = shell("cp ${shellArgument(source.absolutePath)} $remoteArgument && chmod 644 $remoteArgument && echo __OK__")
        check(output.lineSequence().any { it.trim() == "__OK__" }) { output.trim().ifBlank { "复制安装文件失败" } }
    }

    private fun shell(command: String): String = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        output
    }.getOrDefault("")
}

internal fun shellArgument(value: String): String = "'" + value.replace("'", "'\\''") + "'"
