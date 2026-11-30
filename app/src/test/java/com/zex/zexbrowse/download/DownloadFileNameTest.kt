/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class DownloadFileNameTest {
    @Test
    fun cancellingSizeProbeClosesConnectionBeforeResponse() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val probe = async(Dispatchers.IO) {
                DownloadFileName.resolveSize("http://127.0.0.1:${server.localPort}/download")
            }
            server.accept().use { socket ->
                socket.soTimeout = 3_000
                val request = socket.getInputStream().bufferedReader()
                while (!request.readLine().isNullOrEmpty()) {
                    // Wait until the request headers have arrived without sending a response.
                }
                probe.cancel()
                assertEquals(-1, request.read())
            }
        }
    }

    @Test
    fun repairsOnlyWhenLatin1CanEncodeTheWholeName() {
        val garbled = "\u00E4\u00B8\u00AD"
        assertEquals("中.zip", DownloadFileName.readable("$garbled.zip"))
        assertEquals("${garbled}文.zip", DownloadFileName.readable("${garbled}文.zip"))
        assertEquals("café.pdf", DownloadFileName.readable("café.pdf"))
    }

    @Test
    fun queryDecodesOnceAndKeepsOnlyTheFileName() {
        assertEquals(
            "part%2F1.zip",
            DownloadFileName.fromUrl("https://example.com/download?path=dir%2Fsub%5Cpart%252F1.zip")
        )
    }

    @Test
    fun extendedDispositionDecodesOnceAndKeepsOnlyTheFileName() {
        assertEquals(
            "part%5C1.zip",
            DownloadFileName.fromContentDisposition("attachment; filename*=UTF-8''dir%2Fpart%255C1.zip")
        )
    }

    @Test
    fun plainDispositionKeepsLiteralPercentEscapes() {
        assertEquals(
            "part%20one+two.zip",
            DownloadFileName.fromContentDisposition("attachment; filename=\"part%20one+two.zip\"")
        )
    }
}
