// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.engine

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import com.leanbitlab.leantype.voice.IVoiceCallback
import com.leanbitlab.leantype.voice.VoiceConstants
import com.leanbitlab.leantype.voice.VoiceSessionConfig
import com.leanbitlab.leantype.voice.offline.worker.ParakeetWorkerClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Main-process session engine for Parakeet. Reads the utterance exactly like
 * [WhisperEngine] (same trimming and buffering caps), then hands the trimmed
 * s16 PCM to the :parakeet worker process via a cache file — Binder cannot
 * carry tens of megabytes of audio. This class never loads any ggml library.
 */
class ParakeetEngine(context: Context) {

    private val appContext = context.applicationContext
    private val client = ParakeetWorkerClient(appContext)

    /** Reused only for the shared silence trimming and language normalization. */
    private val sharedAudio = WhisperEngine()

    private val isRunning = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)
    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ParakeetAudioThread").apply { isDaemon = true }
    }

    /** Loads the model in the worker (blocking); false means it cannot run. */
    fun loadModel(modelFile: File, threads: Int): Boolean {
        if (!modelFile.exists() || !modelFile.isFile) {
            Log.e(TAG, "Parakeet model file does not exist: ${modelFile.absolutePath}")
            return false
        }
        return client.loadModel(modelFile.absolutePath, threads)
    }

    fun unloadModel() {
        client.unloadModel()
    }

    fun close() {
        client.close()
    }

    fun cancelSession() {
        isCancelled.set(true)
        isRunning.set(false)
    }

    fun startSession(
        audioInput: ParcelFileDescriptor,
        callback: IVoiceCallback,
        config: VoiceSessionConfig?,
        modelFile: File
    ) {
        isRunning.set(true)
        isCancelled.set(false)
        val language = sharedAudio.normalizeLanguageTag(config?.languageTag)
        val numThreads = if (config != null && config.cpuThreads > 0) {
            config.cpuThreads.coerceAtMost(maxOf(1, Runtime.getRuntime().availableProcessors()))
        } else {
            minOf(4, maxOf(1, Runtime.getRuntime().availableProcessors()))
        }

        audioExecutor.execute {
            var inputStream: FileInputStream? = null
            var totalReadBytes = 0L
            var pcmFile: File? = null

            try {
                Log.i(TAG, "Dispatching callback.onSessionStarted")
                callback.onSessionStarted()
                inputStream = FileInputStream(audioInput.fileDescriptor)
                val utterance = sharedAudio.trimLeadingAndTrailingSilence(
                    WhisperEngine.toSamples(readAudio(inputStream) { totalReadBytes += it })
                )

                Log.i(TAG, "Processing utterance on EOF (samples=${utterance.size}, isCancelled=${isCancelled.get()})")
                if (!isCancelled.get() && totalReadBytes > 0 && utterance.isNotEmpty()) {
                    pcmFile = writePcmFile(utterance)
                    // The worker runs to completion even if cancelled meanwhile;
                    // the result is then simply discarded, like a cancelled
                    // Whisper run keeps computing in the background thread.
                    val text = client.transcribePcmFile(
                        pcmFile.absolutePath, modelFile.absolutePath, language, numThreads
                    )
                    Log.i(TAG, "Parakeet result: '$text'")
                    if (!isCancelled.get()) {
                        try {
                            callback.onFinal(text.trim())
                        } catch (e: Exception) {
                            Log.w(TAG, "Remote exception during onFinal", e)
                        }
                    }
                } else if (!isCancelled.get()) {
                    try {
                        callback.onFinal("")
                    } catch (e: Exception) {
                        Log.w(TAG, "Remote exception during empty onFinal", e)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Parakeet audio loop error", e)
                if (!isCancelled.get()) {
                    try {
                        callback.onError(VoiceConstants.VOICE_ERROR_AUDIO_START_FAILED, e.message ?: "Audio processing error")
                    } catch (_: Exception) {}
                }
            } finally {
                isRunning.set(false)
                if (!isCancelled.get()) {
                    try {
                        callback.onSessionEnded()
                    } catch (e: Exception) {
                        Log.w(TAG, "Remote exception during onSessionEnded", e)
                    }
                }
                try { pcmFile?.delete() } catch (_: Exception) {}
                try { inputStream?.close() } catch (_: Exception) {}
                try { audioInput.close() } catch (_: Exception) {}
                Log.i(TAG, "Parakeet session finished. Total read: $totalReadBytes bytes (cancelled=${isCancelled.get()})")
            }
        }
    }

    private fun writePcmFile(samples: ShortArray): File {
        val dir = File(appContext.cacheDir, "parakeet").apply { if (!exists()) mkdirs() }
        val file = File(dir, "utterance.raw")
        val bytes = ByteArray(samples.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
        FileOutputStream(file).use { it.write(bytes) }
        return file
    }

    /** Drains the host pipe until it closes or the session stops; same bound as WhisperEngine. */
    private fun readAudio(input: FileInputStream, onRead: (Int) -> Unit): ByteArray {
        val audio = ByteArrayOutputStream()
        val byteBuffer = ByteArray(FRAME_SIZE_BYTES)
        while (isRunning.get()) {
            val bytesRead = input.read(byteBuffer)
            if (bytesRead <= 0) {
                Log.i(TAG, "EOF reached on audio input stream ($bytesRead)")
                break
            }
            onRead(bytesRead)
            audio.write(byteBuffer, 0, minOf(bytesRead, WhisperEngine.MAX_BUFFERED_BYTES - audio.size()))
        }
        return audio.toByteArray()
    }

    companion object {
        private const val TAG = "ParakeetEngine"
        private const val FRAME_SIZE_BYTES = 960 // 30ms @ 16kHz 16-bit mono
    }
}
