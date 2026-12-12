// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.engine

import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Worker-process side of Parakeet transcription. Lives only in the :parakeet
 * process (see ParakeetWorkerService); every entry point is synchronized
 * because Binder calls arrive on a thread pool while a transcribe session is
 * single-threaded usage by contract.
 */
class ParakeetWorkerEngine {

    private var handle: Long = 0L
    private var loadedPath: String? = null
    private var loadedThreads: Int = 0

    @Synchronized
    fun loadModel(modelPath: String, threads: Int): Boolean {
        if (!ParakeetNative.isNativeLoaded()) {
            Log.e(TAG, "Native parakeet library is not loaded")
            return false
        }
        if (handle != 0L && loadedPath == modelPath && loadedThreads == threads) {
            return true
        }
        unloadLocked()
        return try {
            val ptr = ParakeetNative.nativeOpen(modelPath, threads)
            if (ptr != 0L) {
                handle = ptr
                loadedPath = modelPath
                loadedThreads = threads
                Log.i(TAG, "Parakeet model loaded in worker: ${File(modelPath).name}")
                true
            } else {
                Log.e(TAG, "nativeOpen returned 0 for ${File(modelPath).name}")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception loading Parakeet model in worker", e)
            false
        }
    }

    /** [pcmPath] is a raw little-endian s16 mono 16 kHz file written by the main process. */
    @Synchronized
    fun transcribePcmFile(pcmPath: String, modelPath: String, language: String?, threads: Int): String {
        if (!loadModel(modelPath, threads)) return ""
        val samples = readPcmFile(File(pcmPath)) ?: return ""
        if (samples.isEmpty()) return ""
        val floatPcm = FloatArray(samples.size) { samples[it] / 32768.0f }
        return try {
            ParakeetNative.nativeTranscribe(handle, floatPcm, language).trim()
        } catch (e: Exception) {
            Log.e(TAG, "Parakeet transcription failed in worker", e)
            ""
        }
    }

    @Synchronized
    fun unloadModel() {
        unloadLocked()
    }

    private fun unloadLocked() {
        if (handle != 0L) {
            try {
                ParakeetNative.nativeClose(handle)
            } catch (e: Exception) {
                Log.e(TAG, "Error closing Parakeet handle", e)
            } finally {
                handle = 0L
                loadedPath = null
                loadedThreads = 0
            }
        }
    }

    private fun readPcmFile(file: File): ShortArray? {
        if (!file.exists() || file.length() < 2 || file.length() > MAX_PCM_BYTES) {
            Log.e(TAG, "PCM file missing or out of bounds: ${file.absolutePath} (${file.length()} bytes)")
            return null
        }
        val bytes = try {
            FileInputStream(file).use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read PCM file", e)
            return null
        }
        val samples = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        return samples
    }

    companion object {
        private const val TAG = "ParakeetWorkerEngine"

        /** 30 minutes of s16 audio, matching the buffer cap in the main process */
        private const val MAX_PCM_BYTES = 16000L * 2 * 60 * 30
    }
}
