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

package com.zex.zexbrowse.browser

import com.zex.zexbrowse.data.SecurityScanner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class RiskySiteWarning(val uri: String, val assessment: SecurityScanner.RiskAssessment)

/** Keeps a blocked request until its tab can display a decision to the user. */
internal class RiskyNavigationGate {
    private val allowed = HashSet<String>()
    private val _warnings = MutableStateFlow<Map<String, RiskySiteWarning>>(emptyMap())
    val warnings = _warnings.asStateFlow()

    fun shouldBlock(tabId: String, uri: String, userInitiated: Boolean, mode: String): Boolean {
        if (!userInitiated) return false
        val assessment = SecurityScanner.assessUrl(uri)
        val block = uri !in allowed && when (mode) {
            "basic" -> false
            "enhanced" -> assessment.isRisky
            else -> assessment.level == SecurityScanner.RiskLevel.DANGEROUS
        }
        if (block) {
            _warnings.value = _warnings.value + (tabId to RiskySiteWarning(uri, assessment))
        } else {
            dismiss(tabId)
        }
        return block
    }

    fun dismiss(tabId: String) { _warnings.value = _warnings.value - tabId }

    fun dismiss(tabId: String, warning: RiskySiteWarning) {
        if (_warnings.value[tabId] === warning) dismiss(tabId)
    }

    fun proceed(tabId: String, warning: RiskySiteWarning): String? {
        if (_warnings.value[tabId] !== warning) return null
        dismiss(tabId)
        allowed.add(warning.uri)
        return warning.uri
    }

    fun clearAllowances() { allowed.clear() }
}
