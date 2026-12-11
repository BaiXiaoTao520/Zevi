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

import com.android.bundle.Commands.BuildApksResult
import com.android.bundle.Devices.DeviceSpec
import com.android.tools.build.bundletool.device.ApkMatcher
import com.android.tools.build.bundletool.device.VariantMatcher
import com.android.tools.build.bundletool.model.version.Version
import com.google.protobuf.CodedInputStream
import java.util.Optional
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

private const val TOC_SIZE_LIMIT = 4 * 1024 * 1024

internal fun selectInstallEntries(zip: ZipFile, device: DeviceSpec): List<ZipEntry> {
    val entries = zip.entries().asSequence().filterNot { it.isDirectory }.toList()
    val toc = entries.filter { it.name == "toc.pb" }
    if (toc.isEmpty()) {
        // Without a supported index there is no reliable way to distinguish split APKs from alternatives.
        return listOf(entries.singleOrNull { it.name.endsWith(".apk", ignoreCase = true) }
            ?: error("归档缺少 APK 定向元数据，无法确定兼容的安装组合"))
    }

    val index = toc.single()
    check(index.size in 1L..TOC_SIZE_LIMIT.toLong()) { "APK 定向元数据大小无效" }
    val result = zip.getInputStream(index).use {
        BuildApksResult.parseFrom(CodedInputStream.newInstance(it).apply { setSizeLimit(TOC_SIZE_LIMIT) })
    }
    check(device.sdkVersion > 0 && device.screenDensity > 0 &&
        device.supportedAbisCount > 0 && device.supportedLocalesCount > 0
    ) { "无法确定设备配置" }
    check(result.variantList.none {
        it.targeting.hasTextureCompressionFormatTargeting() || it.targeting.unknownFields.asMap().isNotEmpty()
    }) { "不支持此 APK 变体的定向类型" }
    val variant = VariantMatcher(device).getMatchingVariant(result)
        .orElseThrow { IllegalStateException("没有兼容此设备的 APK 变体") }
    val descriptions = variant.apkSetList.flatMap { module ->
        val targeting = module.moduleMetadata.targeting
        check(!targeting.hasUserCountriesTargeting() && !targeting.hasDeviceGroupTargeting()
            && (targeting.deviceFeatureTargetingCount == 0 || device.deviceFeaturesCount > 0)
            && targeting.deviceFeatureTargetingList.none { it.requiredFeature.featureVersion != 0 }
            && targeting.unknownFields.asMap().isEmpty()
        ) { "不支持此 APK 模块的定向类型" }
        module.apkDescriptionList
    }
    check(descriptions.none {
        val targeting = it.targeting
        targeting.hasTextureCompressionFormatTargeting() || targeting.hasSanitizerTargeting() ||
            targeting.hasDeviceTierTargeting() || targeting.hasCountrySetTargeting() ||
            targeting.hasDeviceGroupTargeting() || targeting.unknownFields.asMap().isNotEmpty()
    }) { "不支持此 APK 的定向类型" }
    check(result.assetSliceSetCount == 0) { "不支持包含独立资源包的 APK 归档" }

    val matching = ApkMatcher(device, Optional.empty(), false, false, true)
        .getMatchingApksFromVariant(variant, Version.of(result.bundletool.version))
    val byPath = descriptions.groupBy { it.path }
    val selected = matching.map { apk ->
        val path = apk.path.toString()
        checkNotNull(byPath[path]?.singleOrNull()) { "APK 定向路径无效或重复" }
    }
    val standalone = selected.singleOrNull()?.hasStandaloneApkMetadata() == true
    check(standalone || (
        selected.all { it.hasSplitApkMetadata() } &&
            selected.zip(matching).count { (description, apk) ->
                apk.moduleName == "base" && description.splitApkMetadata.isMasterSplit &&
                    description.splitApkMetadata.splitId.isEmpty()
            } == 1 &&
            selected.distinctBy { it.splitApkMetadata.splitId }.size == selected.size
        )) { "找不到唯一的基础 APK 或拆分 APK 重复" }

    val byName = entries.groupBy { it.name }
    return selected.map { apk ->
        check(apk.path.endsWith(".apk", ignoreCase = true)) { "APK 定向路径无效" }
        checkNotNull(byName[apk.path]?.singleOrNull()) { "归档中的 APK 缺失或重复" }
    }
}
