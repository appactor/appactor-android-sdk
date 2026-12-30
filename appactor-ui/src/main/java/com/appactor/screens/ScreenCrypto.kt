package com.appactor.screens

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPInputStream

internal object ScreenCrypto {
    private val base64Regex = Regex("^[A-Za-z0-9+/]*={0,2}$")
    internal val sha256HexRegex = Regex("^[0-9a-f]{64}$")
    internal val ed25519KeyIdRegex = Regex("^[0-9a-f]{16}$")

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    /** Strict Base64 decoding rejecting empty strings, whitespace, and non-canonical padding. */
    fun decodeStrictBase64(raw: String): ByteArray? {
        if (raw.isEmpty() || raw.length % 4 != 0 || !base64Regex.matches(raw)) return null
        val decoded = runCatching { Base64.getDecoder().decode(raw) }.getOrNull() ?: return null
        return if (Base64.getEncoder().encodeToString(decoded) == raw) decoded else null
    }

    /**
     * Deterministic JSON serialization (UTF-16/ASCII-sorted keys, compact separators).
     */
    fun canonicalJson(element: JsonElement): String = buildString {
        appendCanonical(element)
    }

    private fun StringBuilder.appendCanonical(element: JsonElement) {
        when (element) {
            is JsonNull -> append("null")
            is JsonPrimitive -> {
                if (element.isString) {
                    appendJsonString(element.content)
                } else {
                    append(element.content)
                }
            }
            is JsonArray -> {
                append('[')
                element.forEachIndexed { index, item ->
                    if (index > 0) append(',')
                    appendCanonical(item)
                }
                append(']')
            }
            is JsonObject -> {
                append('{')
                val sortedKeys = element.keys.sortedWith { a, b -> a.compareTo(b) }
                sortedKeys.forEachIndexed { index, key ->
                    if (index > 0) append(',')
                    appendJsonString(key)
                    append(':')
                    appendCanonical(element.getValue(key))
                }
                append('}')
            }
        }
    }

    private fun StringBuilder.appendJsonString(value: String) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u")
                        append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }

    fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val output = ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) return null
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    fun isGzipMagic(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()

    fun gunzipBounded(gzipBytes: ByteArray, maxOutputBytes: Int): ByteArray? =
        runCatching {
            GZIPInputStream(gzipBytes.inputStream()).use { gzip ->
                readBounded(gzip, maxOutputBytes)
            }
        }.getOrNull()
}
