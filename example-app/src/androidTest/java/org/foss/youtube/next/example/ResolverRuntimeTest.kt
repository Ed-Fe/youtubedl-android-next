package org.foss.youtube.next.example

import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import org.foss.youtube.next.YoutubeDL
import org.foss.youtube.next.YoutubeDLRequest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ResolverRuntimeTest {
    @Test
    fun startsBundledEngineAndResolvesLoopbackMedia() = runBlocking {
        val runner = InstrumentationRegistry.getInstrumentation()
        val expectedPageSize = InstrumentationRegistry.getArguments().getString("pageSize")?.toLong()
        if (expectedPageSize != null) {
            assertEquals(expectedPageSize, Os.sysconf(OsConstants._SC_PAGESIZE))
        }
        YoutubeDL.initializeLib(runner.targetContext)
        val version = YoutubeDL.execute(YoutubeDLRequest(emptyList()).addOption("--version"))
        assertEquals(YoutubeDL.bundledEngineVersion, version.out.trim())

        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val fixture = thread(isDaemon = true, name = "resolver-http-fixture") {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    socket.use {
                        val input = it.getInputStream().bufferedReader()
                        val firstLine = input.readLine() ?: return@use
                        while (!input.readLine().isNullOrEmpty()) {
                            // Read the remaining headers.
                        }
                        val body = if (firstLine.startsWith("HEAD ")) "" else "MP4"
                        val response = "HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\n" +
                            "Content-Length: 3\r\nConnection: close\r\n\r\n" + body
                        it.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                        it.getOutputStream().flush()
                    }
                }
            }
            val url = "http://127.0.0.1:${server.localPort}/fixture.mp4"
            val request = YoutubeDLRequest(url)
                .addOption("--ignore-config")
                .addOption("--no-playlist")
                .addOption("--socket-timeout", 5)
            try {
                val info = YoutubeDL.getCustomInfo(request)
                assertEquals(url, info.url)
            } finally {
                server.close()
                fixture.join(2_000)
            }
        }
    }
}
