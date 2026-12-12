// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.model

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.leanbitlab.leantype.voice.ModelImportRequest
import com.leanbitlab.leantype.voice.ModelState
import com.leanbitlab.leantype.voice.VoiceConstants
import com.leanbitlab.leantype.voice.offline.engine.WhisperNative
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Stores at most one Whisper model (`models/whisper`) and one Parakeet model
 * (`models/parakeet`). The host always imports with `engineType = "whisper"`,
 * so the imported file is sniffed (see [GgufFormat]) and routed to the slot
 * matching its real architecture; the most recently imported slot becomes
 * the active one used by sessions.
 */
class ModelManager(
    private val context: Context,
    private val onPreDeleteModel: ((engineType: String) -> Unit)? = null
) {

    private val modelsDir: File
        get() = File(context.filesDir, "models").apply { if (!exists()) mkdirs() }

    private val prefs
        get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** The engine session transcription should use right now. */
    fun getActiveEngineType(): String = resolveActiveEngine(
        preferred = prefs.getString(KEY_ACTIVE_ENGINE, null),
        whisperReady = isSlotReady(VoiceConstants.ENGINE_WHISPER),
        parakeetReady = isSlotReady(VoiceConstants.ENGINE_PARAKEET),
    )

    fun getModelState(engineType: String): ModelState {
        if (!isKnownEngine(engineType)) return ModelState(engineType, ModelState.STATE_MISSING, "Unsupported engine")

        // The host only ever asks about "whisper"; with a Parakeet model
        // active that query must still report readiness, otherwise the host
        // UI would hide the imported model. Its own "parakeet" slot query
        // (for newer hosts) always reflects the Parakeet file itself.
        val slot = if (engineType == VoiceConstants.ENGINE_PARAKEET) {
            VoiceConstants.ENGINE_PARAKEET
        } else {
            getActiveEngineType()
        }
        val targetFile = File(modelsDir, slot)
        if (!targetFile.exists()) {
            return ModelState(engineType, ModelState.STATE_MISSING, "Model not imported")
        }
        return when {
            isSlotReady(slot) -> ModelState(
                engineType, ModelState.STATE_READY,
                if (slot == VoiceConstants.ENGINE_PARAKEET) "Parakeet model loaded" else "Model loaded"
            )
            slot == VoiceConstants.ENGINE_PARAKEET ->
                ModelState(engineType, ModelState.STATE_ERROR, "Not a valid Parakeet (transcribe.cpp) GGUF model")
            else ->
                ModelState(engineType, ModelState.STATE_ERROR, "Not a valid Whisper ASR model")
        }
    }

    fun isModelReady(engineType: String): Boolean {
        if (!isKnownEngine(engineType)) return false
        val slot = if (engineType == VoiceConstants.ENGINE_PARAKEET) {
            VoiceConstants.ENGINE_PARAKEET
        } else {
            getActiveEngineType()
        }
        return isSlotReady(slot)
    }

    fun getModelDir(engineType: String): File {
        return File(modelsDir, engineType)
    }

    fun importModelSafely(request: ModelImportRequest): Boolean {
        val requestedEngine = request.engineType
        if (!isKnownEngine(requestedEngine)) {
            Log.e(TAG, "Unsupported engine type for import: $requestedEngine")
            return false
        }

        val tmpFile = File(modelsDir, "import_${System.currentTimeMillis()}.tmp")

        try {
            Log.i(TAG, "Starting model import (requested: $requestedEngine), size: ${request.sizeBytes} bytes")
            ParcelFileDescriptor.AutoCloseInputStream(request.file).use { input ->
                FileOutputStream(tmpFile).use { output ->
                    // Models reach ~740 MB (Parakeet Ultra Q8_0); the default
                    // 8 KB copy buffer would take minutes on phone storage.
                    input.copyTo(output, 64 * 1024)
                }
            }

            val sha256 = request.sha256
            if (sha256 != null && !verifySha256(tmpFile, sha256)) {
                Log.e(TAG, "SHA256 verification failed for $requestedEngine import")
                tmpFile.delete()
                return false
            }

            // The file is the source of truth, not the requested engine type:
            // the host sends "whisper" for every import, including Parakeet
            // GGUF files destined for the Parakeet slot.
            val info = GgufFormat.sniff(tmpFile)
            val targetEngine = when (info.kind) {
                GgufFormat.Kind.PARAKEET -> VoiceConstants.ENGINE_PARAKEET
                GgufFormat.Kind.WHISPER -> VoiceConstants.ENGINE_WHISPER
                GgufFormat.Kind.UNKNOWN -> {
                    Log.e(TAG, "Imported file is neither a Whisper nor a Parakeet model (architecture: ${info.architecture})")
                    tmpFile.delete()
                    return false
                }
            }
            Log.i(TAG, "Sniffed imported model: kind=${info.kind} arch=${info.architecture} variant=${info.variant} -> $targetEngine")

            val valid = if (targetEngine == VoiceConstants.ENGINE_PARAKEET) {
                validateParakeetModelOnImport(tmpFile, info)
            } else {
                validateWhisperModelOnImport(tmpFile)
            }
            if (!valid) {
                Log.e(TAG, "Imported file failed $targetEngine validation")
                tmpFile.delete()
                return false
            }

            // Release any in-flight context for the slot being replaced
            onPreDeleteModel?.invoke(targetEngine)

            val finalFile = File(modelsDir, targetEngine)
            finalFile.deleteRecursively()
            val success = tmpFile.renameTo(finalFile)
            if (!success) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }

            // The most recently imported model is the one sessions use.
            prefs.edit().putString(KEY_ACTIVE_ENGINE, targetEngine).apply()
            Log.i(TAG, "Model installed successfully: ${finalFile.absolutePath} (active: $targetEngine)")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import model", e)
            tmpFile.delete()
            return false
        }
    }

    fun deleteModel(engineType: String): Boolean {
        // the name comes over IPC and becomes a path: anything else, like "..", must not reach the file system
        if (!isKnownEngine(engineType)) return false
        // The host's delete button operates on the active model; resolving
        // "whisper" to the active slot keeps that true when Parakeet is in use.
        val slot = if (engineType == VoiceConstants.ENGINE_PARAKEET) {
            VoiceConstants.ENGINE_PARAKEET
        } else {
            getActiveEngineType()
        }
        onPreDeleteModel?.invoke(slot)
        val targetFile = File(modelsDir, slot)
        val deleted = targetFile.deleteRecursively()
        if (prefs.getString(KEY_ACTIVE_ENGINE, null) == slot) {
            prefs.edit().remove(KEY_ACTIVE_ENGINE).apply()
        }
        return deleted
    }

    private fun isSlotReady(engineType: String): Boolean {
        val targetFile = File(modelsDir, engineType)
        if (!targetFile.exists()) return false
        return if (engineType == VoiceConstants.ENGINE_PARAKEET) {
            isParakeetModelFile(targetFile)
        } else {
            isWhisperHeaderValid(targetFile)
        }
    }

    private fun isParakeetModelFile(file: File): Boolean {
        if (!file.exists() || file.length() < MIN_MODEL_BYTES) return false
        // libparakeet_jni is only built for 64-bit ABIs (see CMakeLists.txt);
        // on a 32-bit-only device a Parakeet model can never load, so the
        // slot reports not-ready instead of failing every session.
        if (Build.SUPPORTED_64_BIT_ABIS.isEmpty()) return false
        return GgufFormat.sniff(file).kind == GgufFormat.Kind.PARAKEET
    }

    private fun isWhisperHeaderValid(file: File): Boolean {
        if (!file.exists() || file.length() < 1024) return false

        // Fast magic header check (no JNI, no full model load)
        return try {
            FileInputStream(file).use { fis ->
                val header = ByteArray(4)
                val read = fis.read(header)
                if (read < 4) return false
                val isGguf = header[0] == 0x47.toByte() && header[1] == 0x47.toByte() &&
                        header[2] == 0x55.toByte() && header[3] == 0x46.toByte()
                val magic = String(header, Charsets.US_ASCII)
                val isGgml = magic == "ggml" || magic == "lmgg" || magic == "ggmf" || file.name.startsWith("ggml-")
                isGguf || isGgml
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking whisper file header", e)
            false
        }
    }

    private fun validateParakeetModelOnImport(file: File, info: GgufFormat.Info): Boolean {
        if (info.kind != GgufFormat.Kind.PARAKEET) return false
        if (file.length() < MIN_MODEL_BYTES) {
            Log.w(TAG, "Parakeet model suspiciously small (${file.length()} bytes): ${file.name}")
            return false
        }
        // Full native test load runs in the :parakeet worker process on first
        // use; importing only guarantees the file carries a Parakeet GGUF
        // header (architecture + a transcribe.cpp stt.variant), not that the
        // worker accepts every tensor. A header-valid but broken file is
        // reported as a model error when a session tries to load it.
        if (info.variant.isNullOrBlank()) {
            Log.w(TAG, "Parakeet GGUF without stt.variant, assuming a non-transcribe.cpp schema: ${file.name}")
            return false
        }
        return true
    }

    private fun validateWhisperModelOnImport(file: File): Boolean {
        if (!isWhisperHeaderValid(file)) {
            Log.w(TAG, "File header validation failed for: ${file.name}")
            return false
        }
        // A GGUF whisper file must also sniff as whisper; Parakeet GGUFs were
        // already routed away above, anything else with GGUF magic is not a
        // model this plugin can run.
        val sniffed = GgufFormat.sniff(file)
        if (sniffed.kind == GgufFormat.Kind.UNKNOWN && sniffed.architecture != null) {
            Log.w(TAG, "GGUF architecture '${sniffed.architecture}' is not supported: ${file.name}")
            return false
        }

        // Run full native test load once upon import
        if (WhisperNative.isNativeLoaded()) {
            return try {
                val ptr = WhisperNative.init(file.absolutePath)
                if (ptr != 0L) {
                    WhisperNative.free(ptr)
                    true
                } else {
                    Log.w(TAG, "WhisperNative.init test load failed for: ${file.name}")
                    false
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception during WhisperNative import validation", e)
                false
            }
        }
        return true
    }

    private fun verifySha256(file: File, expectedHash: String): Boolean {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            }
            val hashBytes = digest.digest()
            val hexString = hashBytes.joinToString("") { "%02x".format(it) }
            hexString.equals(expectedHash, ignoreCase = true)
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        private const val TAG = "ModelManager"
        private const val PREFS_NAME = "voice_plugin_models"
        private const val KEY_ACTIVE_ENGINE = "active_engine"

        /** Smallest plausible Parakeet GGUF (110M-parameter Q4 quants start around 90 MB). */
        private const val MIN_MODEL_BYTES = 1024L * 1024

        internal fun isKnownEngine(engineType: String): Boolean =
            engineType == VoiceConstants.ENGINE_WHISPER || engineType == VoiceConstants.ENGINE_PARAKEET

        /** Pure resolution of the active slot, factored out for unit tests. */
        internal fun resolveActiveEngine(preferred: String?, whisperReady: Boolean, parakeetReady: Boolean): String {
            if (preferred == VoiceConstants.ENGINE_PARAKEET && parakeetReady) return VoiceConstants.ENGINE_PARAKEET
            if (preferred == VoiceConstants.ENGINE_WHISPER && whisperReady) return VoiceConstants.ENGINE_WHISPER
            if (whisperReady) return VoiceConstants.ENGINE_WHISPER
            if (parakeetReady) return VoiceConstants.ENGINE_PARAKEET
            return preferred ?: VoiceConstants.ENGINE_WHISPER
        }
    }
}
