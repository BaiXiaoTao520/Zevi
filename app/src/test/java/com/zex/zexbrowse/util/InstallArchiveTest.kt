/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.util

import com.android.bundle.Commands.*
import com.android.bundle.Config.Bundletool
import com.android.bundle.Devices.DeviceSpec
import com.android.bundle.Devices.SdkRuntime
import com.android.bundle.Targeting.*
import com.android.tools.build.bundletool.model.exceptions.IncompatibleDeviceException
import com.google.protobuf.Int32Value
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class InstallArchiveTest {
    private val device = DeviceSpec.newBuilder()
        .setSdkVersion(34)
        .addSupportedAbis("arm64-v8a")
        .addSupportedAbis("armeabi-v7a")
        .setScreenDensity(420)
        .addSupportedLocales("en-US")
        .setSdkRuntime(SdkRuntime.getDefaultInstance())
        .build()

    @Test
    fun selectsOneVariantAndBestAbiRatherThanCombiningAlternatives() {
        val arm64 = Abi.newBuilder().setAlias(Abi.AbiAlias.ARM64_V8A).build()
        val arm32 = Abi.newBuilder().setAlias(Abi.AbiAlias.ARMEABI_V7A).build()
        val toc = toc(
            variant(21, 34, split("old/base.apk", "")),
            variant(
                34, 21,
                split("new/base.apk", ""),
                split("arm64/config.apk", "config.arm64_v8a", abi(arm64, arm32)),
                split("arm32/config.apk", "config.armeabi_v7a", abi(arm32, arm64))
            )
        )
        withZip(toc, "old/base.apk", "new/base.apk", "arm64/config.apk", "arm32/config.apk") { zip ->
            assertEquals(listOf("new/base.apk", "arm64/config.apk"), selectInstallEntries(zip, device).map { it.name })
        }
    }

    @Test
    fun rejectsUnmatchedVariantAndMissingSelectedEntry() {
        val toc = toc(variant(35, null, split("splits/base.apk", "")))
        withZip(toc, "splits/base.apk") { zip ->
            assertThrows(IncompatibleDeviceException::class.java) { selectInstallEntries(zip, device) }
        }
        withZip(toc, "unlisted.apk") { zip ->
            assertThrows(IllegalStateException::class.java) {
                selectInstallEntries(zip, device.toBuilder().setSdkVersion(35).build())
            }
        }
    }

    @Test
    fun acceptsSingleApkButRejectsUnindexedMultiApkArchive() {
        withZip(null, "nested/app.apk") { zip ->
            assertEquals("nested/app.apk", selectInstallEntries(zip, device).single().name)
        }
        withZip(null, "base.apk", "other.apk") { zip ->
            assertThrows(IllegalStateException::class.java) { selectInstallEntries(zip, device) }
        }
    }

    @Test
    fun passesPathCharactersAsOneLiteralShellArgument() {
        val path = "/tmp/apk file's \$PATH `backtick` \"quote\" \\ newline\n.apk"
        val process = ProcessBuilder("sh", "-c", "printf '%s' ${shellArgument(path)}").start()
        assertEquals(path, process.inputStream.bufferedReader().use { it.readText() })
        assertEquals(0, process.waitFor())
    }

    private fun abi(value: Abi, alternative: Abi): ApkTargeting =
        ApkTargeting.newBuilder().setAbiTargeting(
            AbiTargeting.newBuilder().addValue(value).addAlternatives(alternative)
        ).build()

    private fun split(path: String, id: String, targeting: ApkTargeting = ApkTargeting.getDefaultInstance()) =
        ApkDescription.newBuilder().setPath(path).setTargeting(targeting)
            .setSplitApkMetadata(SplitApkMetadata.newBuilder().setSplitId(id).setIsMasterSplit(id.isEmpty()))
            .build()

    private fun variant(min: Int, alternative: Int?, vararg apks: ApkDescription): Variant {
        val sdk = SdkVersionTargeting.newBuilder().addValue(SdkVersion.newBuilder().setMin(Int32Value.of(min)))
        alternative?.let { sdk.addAlternatives(SdkVersion.newBuilder().setMin(Int32Value.of(it))) }
        return Variant.newBuilder().setTargeting(VariantTargeting.newBuilder().setSdkVersionTargeting(sdk))
            .addApkSet(
                ApkSet.newBuilder().setModuleMetadata(
                    ModuleMetadata.newBuilder().setName("base").setDeliveryType(DeliveryType.INSTALL_TIME)
                ).addAllApkDescription(apks.toList())
            ).build()
    }

    private fun toc(vararg variants: Variant): BuildApksResult =
        BuildApksResult.newBuilder().setBundletool(Bundletool.newBuilder().setVersion("1.18.3"))
            .addAllVariant(variants.toList()).build()

    private fun withZip(toc: BuildApksResult?, vararg paths: String, test: (ZipFile) -> Unit) {
        val file = File.createTempFile("install-archive", ".zip")
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                if (toc != null) {
                    zip.putNextEntry(ZipEntry("toc.pb"))
                    toc.writeTo(zip)
                    zip.closeEntry()
                }
                paths.forEach { path ->
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(1)
                    zip.closeEntry()
                }
            }
            ZipFile(file).use(test)
        } finally {
            file.delete()
        }
    }
}
