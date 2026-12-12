// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.model

import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Sniffs a model file dropped into the plugin by the host's import flow.
 *
 * The host always sends `engineType = "whisper"`, so the file itself is the
 * only source of truth: legacy Whisper `.bin` (ggml magic), Whisper GGUF
 * (`general.architecture == "whisper"`), or Parakeet GGUF for transcribe.cpp
 * (`general.architecture == "parakeet"`, `stt.*` KV schema, e.g.
 * handy-computer/parakeet-ultra-Q8_0.gguf). Mudler's parakeet.cpp schema
 * (`parakeet.*` KV keys) carries the same architecture value, but its runtime
 * is not integrated here; the transcribe.cpp loader rejects such files at
 * load time, which is reported as a model error in the session flow.
 *
 * Only the GGUF header/KV section is read; tensor data is never touched.
 */
object GgufFormat {

    enum class Kind { WHISPER, PARAKEET, UNKNOWN }

    data class Info(
        val kind: Kind,
        val architecture: String? = null,
        val variant: String? = null,
    )

    private val UNKNOWN = Info(Kind.UNKNOWN)

    fun sniff(file: File): Info = try {
        FileInputStream(file).use { sniff(it) }
    } catch (e: Exception) {
        UNKNOWN
    }

    internal fun sniff(input: InputStream): Info {
        val reader = Reader(input)
        val magic = reader.bytes(4) ?: return UNKNOWN
        val magicStr = String(magic, Charsets.US_ASCII)
        if (magicStr == "ggml" || magicStr == "lmgg" || magicStr == "ggmf") {
            return Info(Kind.WHISPER)
        }
        if (magicStr != "GGUF") return UNKNOWN

        val version = reader.u32() ?: return UNKNOWN
        if (version < 2u || version > 3u) return UNKNOWN
        reader.u64() ?: return UNKNOWN // tensor count
        val kvCount = reader.u64() ?: return UNKNOWN
        if (kvCount > 1_000_000uL) return UNKNOWN

        var architecture: String? = null
        var variant: String? = null
        var i = 0uL
        while (i < kvCount) {
            val key = reader.ggufString() ?: break
            val type = reader.u32() ?: break
            when (type) {
                8u -> { // STRING
                    val value = reader.ggufString() ?: break
                    when (key) {
                        "general.architecture" -> architecture = value
                        "stt.variant" -> variant = value
                    }
                }
                9u -> { // ARRAY: elem type u32, count u64, elements
                    val elemType = reader.u32() ?: break
                    val count = reader.u64() ?: break
                    if (!reader.skipArray(elemType, count)) break
                }
                else -> {
                    val size = scalarSize(type.toInt()) ?: break
                    if (!reader.skip(size.toLong())) break
                }
            }
            i++
        }

        val kind = when (architecture) {
            "parakeet" -> Kind.PARAKEET
            "whisper" -> Kind.WHISPER
            else -> Kind.UNKNOWN
        }
        return Info(kind, architecture, variant)
    }

    private fun scalarSize(type: Int): Int? = when (type) {
        0, 1, 7 -> 1 // UINT8, INT8, BOOL
        2, 3 -> 2 // UINT16, INT16
        4, 5, 6 -> 4 // UINT32, INT32, FLOAT32
        10, 11, 12 -> 8 // UINT64, INT64, FLOAT64
        else -> null
    }

    /** Little-endian cursor over the stream; every read returns null on EOF/truncation. */
    private class Reader(private val input: InputStream) {
        fun bytes(n: Int): ByteArray? {
            if (n < 0) return null
            val out = ByteArray(n)
            var read = 0
            while (read < n) {
                val r = input.read(out, read, n - read)
                if (r < 0) return null
                read += r
            }
            return out
        }

        fun skip(n: Long): Boolean {
            var left = n
            while (left > 0) {
                val skipped = input.skip(left)
                if (skipped > 0) {
                    left -= skipped
                } else {
                    // Some streams need a read to make progress.
                    if (input.read() < 0) return false
                    left--
                }
            }
            return true
        }

        fun u16(): UInt? {
            val b = bytes(2) ?: return null
            return (b[0].toUShort().toUInt()) or (b[1].toUShort().toUInt() shl 8)
        }

        fun u32(): UInt? {
            val b = bytes(4) ?: return null
            var v = 0u
            for (i in 3 downTo 0) v = (v shl 8) or (b[i].toUByte().toUInt())
            return v
        }

        fun u64(): ULong? {
            val b = bytes(8) ?: return null
            var v = 0uL
            for (i in 7 downTo 0) v = (v shl 8) or (b[i].toULong().toULong() and 0xffuL)
            return v
        }

        fun ggufString(): String? {
            val len = u64() ?: return null
            if (len > 1_000_000uL) return null
            val b = bytes(len.toInt()) ?: return null
            return String(b, Charsets.UTF_8)
        }

        fun skipArray(elemType: UInt, count: ULong): Boolean {
            val t = elemType.toInt()
            if (t == 8) { // array of STRING
                var i = 0uL
                while (i < count) {
                    val len = u64() ?: return false
                    if (len > 1_000_000uL || !skip(len.toLong())) return false
                    i++
                }
                return true
            }
            val elemSize = scalarSize(t) ?: return false
            // Guard against absurd counts overflowing the skip.
            if (count > (Long.MAX_VALUE / elemSize).toULong()) return false
            return skip(count.toLong() * elemSize)
        }
    }
}
