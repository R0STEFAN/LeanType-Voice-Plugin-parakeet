// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GgufFormatTest {

    @Test fun parakeetGgufIsDetectedWithVariant() {
        val info = GgufFormat.sniff(ByteArrayInputStream(parakeetGguf()))
        assertEquals(GgufFormat.Kind.PARAKEET, info.kind)
        assertEquals("parakeet", info.architecture)
        assertEquals("tdt-0.6b-ultra", info.variant)
    }

    @Test fun whisperGgufIsDetected() {
        val bytes = gguf {
            kvString("general.architecture", "whisper")
            kvString("general.name", "whisper-tiny")
        }
        val info = GgufFormat.sniff(ByteArrayInputStream(bytes))
        assertEquals(GgufFormat.Kind.WHISPER, info.kind)
        assertNull(info.variant)
    }

    @Test fun legacyGgmlMagicIsWhisper() {
        val info = GgufFormat.sniff(ByteArrayInputStream("ggml-rest-of-file".toByteArray()))
        assertEquals(GgufFormat.Kind.WHISPER, info.kind)
    }

    @Test fun unknownArchitectureIsUnknownButNamed() {
        val bytes = gguf { kvString("general.architecture", "llama") }
        val info = GgufFormat.sniff(ByteArrayInputStream(bytes))
        assertEquals(GgufFormat.Kind.UNKNOWN, info.kind)
        assertEquals("llama", info.architecture)
    }

    @Test fun truncatedAndGarbageFilesAreUnknown() {
        assertEquals(GgufFormat.Kind.UNKNOWN, GgufFormat.sniff(ByteArrayInputStream(ByteArray(0))).kind)
        assertEquals(GgufFormat.Kind.UNKNOWN, GgufFormat.sniff(ByteArrayInputStream("nope".toByteArray())).kind)
        val truncated = parakeetGguf().copyOf(20)
        assertEquals(GgufFormat.Kind.UNKNOWN, GgufFormat.sniff(ByteArrayInputStream(truncated)).kind)
    }

    /** Parakeet Ultra shaped header: mixed scalar/array KVs around the routing keys. */
    private fun parakeetGguf(): ByteArray = gguf {
        kvBool("stt.capability.streaming", false)
        kvU32("general.file_type", 6)
        kvString("general.architecture", "parakeet")
        kvF32("some.threshold", 0.5f)
        kvStringArray("general.languages", listOf("en", "de", "uk"))
        kvU32Array("stt.parakeet.tdt.durations", listOf(0, 1, 2, 3))
        kvString("stt.variant", "tdt-0.6b-ultra")
    }

    private class Builder {
        val out = ByteArrayOutputStream()
        var kvCount = 0

        private fun bytes8(): ByteBuffer = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)

        fun raw(b: ByteArray) { out.write(b) }
        fun u32(v: Int) { val bb = bytes8(); bb.putInt(0, v); out.write(bb.array(), 0, 4) }
        fun u64(v: Long) { val bb = bytes8(); bb.putLong(0, v); out.write(bb.array(), 0, 8) }
        fun f32(v: Float) { val bb = bytes8(); bb.putFloat(0, v); out.write(bb.array(), 0, 4) }
        fun str(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            u64(b.size.toLong())
            out.write(b)
        }
        fun kvString(k: String, v: String) { kvCount++; str(k); u32(8); str(v) }
        fun kvBool(k: String, v: Boolean) { kvCount++; str(k); u32(7); out.write(if (v) 1 else 0) }
        fun kvU32(k: String, v: Int) { kvCount++; str(k); u32(4); u32(v) }
        fun kvF32(k: String, v: Float) { kvCount++; str(k); u32(6); f32(v) }
        fun kvU32Array(k: String, values: List<Int>) {
            kvCount++; str(k); u32(9); u32(4); u64(values.size.toLong()); values.forEach { u32(it) }
        }
        fun kvStringArray(k: String, values: List<String>) {
            kvCount++; str(k); u32(9); u32(8); u64(values.size.toLong()); values.forEach { str(it) }
        }
    }

    private fun gguf(block: Builder.() -> Unit): ByteArray {
        val body = Builder().apply(block)
        val header = Builder()
        header.raw("GGUF".toByteArray(Charsets.US_ASCII))
        header.u32(3)
        header.u64(0) // tensor count
        header.u64(body.kvCount.toLong())
        header.raw(body.out.toByteArray())
        return header.out.toByteArray()
    }
}
