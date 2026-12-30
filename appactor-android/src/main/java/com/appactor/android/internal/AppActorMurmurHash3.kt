package com.appactor.android.internal

internal data class AppActorBucketVariant(
    val id: String,
    val weightBp: Int,
    val position: Int,
)

/**
 * MurmurHash3 x86 32-bit deterministic bucketing helper matching the backend and sibling SDKs.
 * Uses UTF-8 bytes and unsigned 32-bit modulo arithmetic.
 */
internal object AppActorMurmurHash3 {
    const val BUCKET_MODULO: UInt = 10_000u

    private val C1: Int = 0xcc9e2d51u.toInt()
    private val C2: Int = 0x1b873593u.toInt()
    private val M_ADD: Int = 0xe6546b64u.toInt()
    private val FMIX1: Int = 0x85ebca6bu.toInt()
    private val FMIX2: Int = 0xc2b2ae35u.toInt()

    fun hash32(input: String, seed: Int = 0): UInt {
        val data = input.toByteArray(Charsets.UTF_8)
        val length = data.size
        var h1 = seed

        val roundedEnd = length and -4
        var i = 0
        while (i < roundedEnd) {
            var k1 = (data[i].toInt() and 0xff) or
                ((data[i + 1].toInt() and 0xff) shl 8) or
                ((data[i + 2].toInt() and 0xff) shl 16) or
                ((data[i + 3].toInt() and 0xff) shl 24)
            i += 4

            k1 *= C1
            k1 = (k1 shl 15) or (k1 ushr 17)
            k1 *= C2

            h1 = h1 xor k1
            h1 = (h1 shl 13) or (h1 ushr 19)
            h1 = h1 * 5 + M_ADD
        }

        var k1 = 0
        when (length and 3) {
            3 -> {
                k1 = (data[roundedEnd + 2].toInt() and 0xff) shl 16
                k1 = k1 or ((data[roundedEnd + 1].toInt() and 0xff) shl 8)
                k1 = k1 or (data[roundedEnd].toInt() and 0xff)
                k1 *= C1
                k1 = (k1 shl 15) or (k1 ushr 17)
                k1 *= C2
                h1 = h1 xor k1
            }
            2 -> {
                k1 = (data[roundedEnd + 1].toInt() and 0xff) shl 8
                k1 = k1 or (data[roundedEnd].toInt() and 0xff)
                k1 *= C1
                k1 = (k1 shl 15) or (k1 ushr 17)
                k1 *= C2
                h1 = h1 xor k1
            }
            1 -> {
                k1 = data[roundedEnd].toInt() and 0xff
                k1 *= C1
                k1 = (k1 shl 15) or (k1 ushr 17)
                k1 *= C2
                h1 = h1 xor k1
            }
        }

        h1 = h1 xor length
        h1 = h1 xor (h1 ushr 16)
        h1 *= FMIX1
        h1 = h1 xor (h1 ushr 13)
        h1 *= FMIX2
        h1 = h1 xor (h1 ushr 16)

        return h1.toUInt()
    }

    fun bucket(installId: String, salt: String, seed: Int = 0): Int {
        require(installId.isNotBlank()) { "installId must not be blank." }
        return (hash32("$installId:$salt", seed) % BUCKET_MODULO).toInt()
    }

    fun selectVariantId(
        installId: String,
        salt: String,
        variants: List<AppActorBucketVariant>,
        seed: Int = 0,
    ): String? {
        if (variants.isEmpty()) return null
        val sorted = variants.sortedWith(compareBy<AppActorBucketVariant>({ it.position }, { it.id }))
        val targetBucket = bucket(installId, salt, seed)
        var cumulative = 0
        for (variant in sorted) {
            cumulative += variant.weightBp
            if (targetBucket < cumulative) {
                return variant.id
            }
        }
        return sorted.lastOrNull()?.id
    }
}
