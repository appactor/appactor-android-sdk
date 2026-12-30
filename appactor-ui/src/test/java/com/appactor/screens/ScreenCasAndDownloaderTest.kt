package com.appactor.screens

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ScreenCasAndDownloaderTest {
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("appactor-screens-cas-test").toFile()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun `downloader preserves Accept-Encoding gzip and verifies raw wire bytes`() = runBlocking {
        val json = """{"id":"screen-1","title":"Hello"}""".toByteArray(Charsets.UTF_8)
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", json)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json; charset=utf-8")
                .addHeader("Content-Encoding", "gzip")
                .setBody(Buffer().write(gz)),
        )

        val downloader = ScreenPackDownloader(OkHttpClient(), allowInsecureLocalhost = true)
        val baseUrl = server.url("/").toString().trimEnd('/')
        val result = downloader.download(baseUrl, artifact)

        val recorded = server.takeRequest()
        assertEquals("gzip", recorded.getHeader("Accept-Encoding"))
        assertEquals("/${artifact.r2Key}", recorded.path)
        assertTrue(result is ScreenOperationResult.Success)
        assertArrayEquals(json, (result as ScreenOperationResult.Success).value)
    }

    @Test
    fun `downloader verifies plain json without gzip magic`() = runBlocking {
        val json = """{"plain":true}""".toByteArray(Charsets.UTF_8)
        val (artifact, _) = ScreenTestFixtures.buildArtifact("en-US", json)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(Buffer().write(json)),
        )

        val downloader = ScreenPackDownloader(OkHttpClient(), allowInsecureLocalhost = true)
        val result = downloader.download(server.url("/").toString().trimEnd('/'), artifact)
        assertTrue(result is ScreenOperationResult.Success)
        assertArrayEquals(json, (result as ScreenOperationResult.Success).value)
    }

    @Test
    fun `downloader rejects gzip bomb over 512 KiB and hash mismatches without corrupting CAS`() = runBlocking {
        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val cas = ScreenCasStore(namespace)

        val goodJson = """{"valid":1}""".toByteArray(Charsets.UTF_8)
        val goodSha = ScreenCrypto.sha256Hex(goodJson)
        assertTrue(cas.put(goodSha, goodJson))

        // Gzip bomb: 600 KiB of zeroes compresses to < 1 KiB.
        val bombJson = ByteArray(600 * 1024) { 'a'.code.toByte() }
        val bombGz = ScreenTestFixtures.gzip(bombJson)
        assertTrue(bombGz.size < ScreenPackValidator.MAX_GZIP_BYTES)
        val bombArtifact = ScreenBuildArtifact(
            language = "en-US",
            r2Key = "packs/v1/${ScreenTestFixtures.CDN_NAMESPACE}/${ScreenCrypto.sha256Hex(bombGz)}.json.gz",
            jsonSha256 = ScreenCrypto.sha256Hex(bombJson),
            gzipSha256 = ScreenCrypto.sha256Hex(bombGz),
            jsonBytes = ScreenPackValidator.MAX_JSON_BYTES,
            gzipBytes = bombGz.size,
            verifiedAt = "2026-12-26T10:00:00.000Z",
        )
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(bombGz)),
        )
        val downloader = ScreenPackDownloader(OkHttpClient(), allowInsecureLocalhost = true)
        val bombResult = downloader.download(server.url("/").toString().trimEnd('/'), bombArtifact)
        assertTrue(bombResult is ScreenOperationResult.Failure)

        // Wrong gzipSha256 / jsonSha256.
        val (validArtifact, gz) = ScreenTestFixtures.buildArtifact("en-US", goodJson)
        val badGzipShaArtifact = validArtifact.copy(gzipSha256 = "f".repeat(64))
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz)),
        )
        assertTrue(downloader.download(server.url("/").toString().trimEnd('/'), badGzipShaArtifact) is ScreenOperationResult.Failure)

        val badJsonShaArtifact = validArtifact.copy(jsonSha256 = "e".repeat(64))
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz)),
        )
        assertTrue(downloader.download(server.url("/").toString().trimEnd('/'), badJsonShaArtifact) is ScreenOperationResult.Failure)

        // Prior valid CAS entry remains intact.
        assertArrayEquals(goodJson, cas.get(goodSha))
    }

    @Test
    fun `cas enforces LRU eviction and drops corrupt disk files on read`() {
        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val cas = ScreenCasStore(namespace, maxBytes = 100L, maxEntries = 2)

        val a = "a".repeat(20).toByteArray()
        val b = "b".repeat(20).toByteArray()
        val c = "c".repeat(20).toByteArray()
        val shaA = ScreenCrypto.sha256Hex(a)
        val shaB = ScreenCrypto.sha256Hex(b)
        val shaC = ScreenCrypto.sha256Hex(c)

        assertTrue(cas.put(shaA, a))
        assertTrue(cas.put(shaB, b))
        // Touch A so B becomes least recently used.
        assertArrayEquals(a, cas.get(shaA))
        assertTrue(cas.put(shaC, c))

        assertArrayEquals(a, cas.get(shaA))
        assertNull(cas.get(shaB))
        assertArrayEquals(c, cas.get(shaC))
        assertEquals(2, cas.stats().entryCount)

        // Corrupt file C on disk -> get evicts it cleanly.
        namespace.packFile(shaC).writeBytes("corrupted".toByteArray())
        assertNull(cas.get(shaC))
        assertEquals(1, cas.stats().entryCount)
        assertTrue(!namespace.packFile(shaC).exists())
    }
}
