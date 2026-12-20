package com.bandmr.app.separation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ModelDownloadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test(timeout = 10_000)
    fun `본문이 Content-Length보다 짧게 끊기면 부분 파일을 남기고 다음 요청에서 이어받는다`() = runBlocking {
        val payload = ByteArray(16_384) { (it * 31 + 7).toByte() }
        val split = 6_000
        val sha = sha256(payload)
        val partial = File(tmp.root, "model.tmp")

        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val worker = thread(isDaemon = true) {
                // 1차 요청: 전체 길이를 선언하고 앞부분만 보낸 뒤 연결을 끊는다.
                server.accept().use { socket ->
                    readRequestHeaders(socket.getInputStream())
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Length: ${payload.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray()
                    )
                    out.write(payload, 0, split)
                    out.flush()
                }
                // 2차 요청: Range 헤더를 받아 나머지를 206으로 이어 보낸다.
                server.accept().use { socket ->
                    val headers = readRequestHeaders(socket.getInputStream())
                    val range = headers.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                    val offset = range?.substringAfter("bytes=")?.substringBefore('-')?.trim()?.toInt() ?: 0
                    val remaining = payload.size - offset
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 206 Partial Content\r\n" +
                                "Content-Length: $remaining\r\n" +
                                "Content-Range: bytes $offset-${payload.size - 1}/${payload.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray()
                    )
                    out.write(payload, offset, remaining)
                    out.flush()
                }
            }
            try {
                val url = "http://127.0.0.1:${server.localPort}/model.bin"
                try {
                    downloadPinnedModel(partial, url, sha) {}
                    fail("중간에 끊긴 다운로드는 실패해야 한다")
                } catch (_: IOException) {
                    assertTrue("이어받기를 위해 부분 파일이 남아야 한다", partial.exists())
                    assertArrayEquals(payload.copyOfRange(0, split), partial.readBytes())
                }

                downloadPinnedModel(partial, url, sha) {}
                assertArrayEquals(payload, partial.readBytes())
            } finally {
                worker.join(2_000)
            }
        }
    }

    @Test(timeout = 10_000)
    fun `전량 수신 후 해시가 다르면 손상된 부분 파일을 삭제한다`() = runBlocking {
        val payload = ByteArray(4_096) { it.toByte() }
        val wrongSha = "0".repeat(64)
        val partial = File(tmp.root, "corrupt.tmp")

        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val worker = thread(isDaemon = true) {
                server.accept().use { socket ->
                    readRequestHeaders(socket.getInputStream())
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Length: ${payload.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray()
                    )
                    out.write(payload)
                    out.flush()
                }
            }
            try {
                val url = "http://127.0.0.1:${server.localPort}/corrupt.bin"
                try {
                    downloadPinnedModel(partial, url, wrongSha) {}
                    fail("해시 불일치는 실패해야 한다")
                } catch (_: IOException) {
                    assertFalse("무결성 오류 시 부분 파일을 삭제해야 한다", partial.exists())
                }
            } finally {
                worker.join(2_000)
            }
        }
    }

    @Test(timeout = 10_000)
    fun `수신 대기 중 코루틴이 취소되면 연결을 끊고 부분 파일을 유지한 채 취소된다`() = runBlocking {
        val partial = File(tmp.root, "cancel.tmp")
        val firstChunkSent = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)

        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val worker = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        readRequestHeaders(socket.getInputStream())
                        val out = socket.getOutputStream()
                        out.write(
                            (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: 1000000\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray()
                        )
                        out.write(ByteArray(2_048) { 42 })
                        out.flush()
                        firstChunkSent.countDown()
                        releaseServer.await(5, TimeUnit.SECONDS)
                    }
                }
            }
            try {
                val url = "http://127.0.0.1:${server.localPort}/slow.bin"
                var caught: Throwable? = null
                val job = launch(Dispatchers.IO) {
                    try {
                        downloadPinnedModel(partial, url, "0".repeat(64)) {}
                    } catch (t: Throwable) {
                        caught = t
                        throw t
                    }
                }
                assertTrue(firstChunkSent.await(5, TimeUnit.SECONDS))
                // 첫 청크가 디스크에 쓰일 시간을 잠시 준 뒤 취소한다.
                val deadline = System.nanoTime() + 1_000_000_000L
                while (partial.length() == 0L && System.nanoTime() < deadline) Thread.sleep(5)
                job.cancelAndJoin()
                assertTrue("취소는 CancellationException이어야 한다: $caught", caught is CancellationException)
                assertTrue("취소 후 이어받기용 부분 파일이 남아야 한다", partial.exists() && partial.length() > 0L)
            } finally {
                releaseServer.countDown()
                worker.join(2_000)
            }
        }
    }

    @Test(timeout = 10_000)
    fun `이어받기 시작 시 다음 퍼센트 경계 전에도 기존 진행률을 즉시 알린다`() = runBlocking {
        val payload = ByteArray(1_000) { (it * 17 + 3).toByte() }
        val offset = 995
        val sha = sha256(payload)
        val partial = File(tmp.root, "resume_progress.tmp").apply {
            writeBytes(payload.copyOfRange(0, offset))
        }
        val resumedReported = CountDownLatch(1)
        val reported = mutableListOf<Float>()

        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val worker = thread(isDaemon = true) {
                server.accept().use { socket ->
                    readRequestHeaders(socket.getInputStream())
                    val remaining = payload.size - offset
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 206 Partial Content\r\n" +
                                "Content-Length: $remaining\r\n" +
                                "Content-Range: bytes $offset-${payload.size - 1}/${payload.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray()
                    )
                    out.flush()
                    resumedReported.await(5, TimeUnit.SECONDS)
                    out.write(payload, offset, remaining)
                    out.flush()
                }
            }
            try {
                val url = "http://127.0.0.1:${server.localPort}/resume.bin"
                downloadPinnedModel(partial, url, sha) { progress ->
                    reported += progress
                    if (progress >= 0.99f) resumedReported.countDown()
                }
                assertTrue("206 수신 직후 이어받기 진행률이 보고되어야 한다: $reported", reported.size >= 2)
                assertEquals(offset.toFloat() / payload.size, reported.first(), 1e-4f)
                assertEquals(1f, reported.last(), 1e-4f)
                assertArrayEquals(payload, partial.readBytes())
            } finally {
                resumedReported.countDown()
                worker.join(2_000)
            }
        }
    }

    private fun readRequestHeaders(input: java.io.InputStream): List<String> {
        val reader = BufferedReader(InputStreamReader(input))
        val lines = mutableListOf<String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            lines += line
        }
        return lines
    }

    private fun sha256(bytes: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
