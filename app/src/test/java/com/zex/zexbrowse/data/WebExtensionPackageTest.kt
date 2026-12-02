/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.data

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetSocketAddress

class WebExtensionPackageTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val payload = byteArrayOf(1, 2, 3)

    @Test
    fun keepsCompletedPackage() = runBlocking {
        val file = temp.newFile("complete.xpi")
        withResponse(payload.size) { url ->
            assertEquals(file, downloadExtensionPackage(file, url))
            assertArrayEquals(payload, file.readBytes())
        }
    }

    @Test
    fun removesPartialPackageWhenResponseIsTruncated() = runBlocking {
        val file = temp.newFile("partial.xpi")
        withResponse(payload.size + 1) { url ->
            assertNull(downloadExtensionPackage(file, url))
            assertFalse(file.exists())
        }
    }

    private suspend fun withResponse(contentLength: Int, check: suspend (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/addon.xpi") { exchange ->
            try {
                exchange.responseHeaders.set("Connection", "close")
                exchange.sendResponseHeaders(200, contentLength.toLong())
                exchange.responseBody.write(payload)
            } finally {
                try {
                    exchange.responseBody.close()
                } catch (_: IOException) {
                    // Closing a deliberately truncated response also fails on the server.
                    exchange.close()
                }
            }
        }
        server.start()
        try {
            check("http://127.0.0.1:${server.address.port}/addon.xpi")
        } finally {
            server.stop(0)
        }
    }
}
