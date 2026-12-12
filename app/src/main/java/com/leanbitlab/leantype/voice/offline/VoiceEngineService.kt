// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.leanbitlab.leantype.voice.IVoiceCallback
import com.leanbitlab.leantype.voice.IVoiceEngine
import com.leanbitlab.leantype.voice.ModelImportRequest
import com.leanbitlab.leantype.voice.ModelState
import com.leanbitlab.leantype.voice.VoiceConstants
import com.leanbitlab.leantype.voice.VoiceEngineInfo
import com.leanbitlab.leantype.voice.VoiceSessionConfig
import com.leanbitlab.leantype.voice.offline.engine.CpuSupport
import com.leanbitlab.leantype.voice.offline.engine.ParakeetEngine
import com.leanbitlab.leantype.voice.offline.engine.WhisperEngine
import com.leanbitlab.leantype.voice.offline.engine.WhisperNative
import com.leanbitlab.leantype.voice.offline.model.ModelManager
import com.leanbitlab.leantype.voice.offline.security.CallerCheck

class VoiceEngineService : Service() {

    private lateinit var modelManager: ModelManager
    private lateinit var whisperEngine: WhisperEngine
    private lateinit var parakeetEngine: ParakeetEngine
    @Volatile private var isSessionActive = false

    private val modelExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ModelImportThread").apply { isDaemon = true }
    }

    private fun enforceHost() = CallerCheck.enforceHost(packageManager)

    private val binder = object : IVoiceEngine.Stub() {

        override fun getInfo(): VoiceEngineInfo {
            enforceHost()
            return VoiceEngineInfo(
                contractVersion = VoiceConstants.VOICE_CONTRACT_VERSION,
                pluginId = "com.leanbitlab.leantype.voice.offline",
                // The host selects this plugin through supportsWhisper and
                // always imports as "whisper"; both engines live behind that
                // slot (the imported file's architecture decides, see
                // ModelManager), so supportsWhisper stays true.
                displayName = "LeanType Voice Plugin (Whisper + Parakeet)",
                supportsVosk = false,
                supportsWhisper = true,
                supportsHybrid = false
            )
        }

        override fun getModelState(engineType: String?): ModelState {
            enforceHost()
            val type = engineType ?: VoiceConstants.ENGINE_WHISPER
            return modelManager.getModelState(type)
        }

        override fun importModel(request: ModelImportRequest?) {
            enforceHost()
            if (request != null) {
                modelExecutor.execute {
                    try {
                        modelManager.importModelSafely(request)
                    } catch (e: Exception) {
                        Log.e("VoiceEngineService", "Background import failed", e)
                    }
                }
            }
        }

        override fun unloadModel(engineType: String?) {
            enforceHost()
            when (engineType) {
                VoiceConstants.ENGINE_PARAKEET -> parakeetEngine.unloadModel()
                VoiceConstants.ENGINE_WHISPER -> whisperEngine.releaseContext()
                else -> {
                    whisperEngine.releaseContext()
                    parakeetEngine.unloadModel()
                }
            }
        }

        override fun deleteModel(engineType: String?) {
            enforceHost()
            val type = engineType ?: VoiceConstants.ENGINE_WHISPER
            whisperEngine.releaseContext()
            parakeetEngine.unloadModel()
            modelManager.deleteModel(type)
        }

        override fun startSession(
            config: VoiceSessionConfig?,
            audioInput: ParcelFileDescriptor?,
            callback: IVoiceCallback?
        ) {
            enforceHost()
            if (audioInput == null || callback == null) return

            if (isSessionActive) {
                whisperEngine.cancelSession()
                parakeetEngine.cancelSession()
                isSessionActive = false
            }

            Log.i(TAG, "Starting ${modelManager.getActiveEngineType()} session")

            val wrappedCallback = object : IVoiceCallback.Stub() {
                override fun onSessionStarted() {
                    callback.onSessionStarted()
                }

                override fun onPartial(partialText: String?) {
                    callback.onPartial(partialText)
                }

                override fun onFinal(finalText: String?) {
                    isSessionActive = false
                    callback.onFinal(finalText)
                }

                override fun onError(code: Int, message: String?) {
                    isSessionActive = false
                    callback.onError(code, message)
                }

                override fun onSessionEnded() {
                    isSessionActive = false
                    callback.onSessionEnded()
                }
            }

            if (!WhisperNative.isCpuSupported) {
                try { audioInput.close() } catch (_: Exception) {}
                callback.onError(VoiceConstants.VOICE_ERROR_UNSUPPORTED_CPU, CpuSupport.UNSUPPORTED_MESSAGE)
                return
            }

            if (!modelManager.isModelReady(VoiceConstants.ENGINE_WHISPER)) {
                try { audioInput.close() } catch (_: Exception) {}
                callback.onError(VoiceConstants.VOICE_ERROR_MODEL_MISSING, "Whisper model not ready")
                return
            }

            val activeEngine = modelManager.getActiveEngineType()
            val numThreads = if (config != null && config.cpuThreads > 0) {
                config.cpuThreads.coerceAtMost(maxOf(1, Runtime.getRuntime().availableProcessors()))
            } else {
                minOf(4, maxOf(1, Runtime.getRuntime().availableProcessors()))
            }

            isSessionActive = true
            if (activeEngine == VoiceConstants.ENGINE_PARAKEET) {
                val parakeetModelFile = modelManager.getModelDir(VoiceConstants.ENGINE_PARAKEET)
                if (!parakeetEngine.loadModel(parakeetModelFile, numThreads)) {
                    isSessionActive = false
                    try { audioInput.close() } catch (_: Exception) {}
                    callback.onError(VoiceConstants.VOICE_ERROR_MODEL_INVALID, "Failed to initialize Parakeet model")
                    return
                }
                parakeetEngine.startSession(audioInput, wrappedCallback, config, parakeetModelFile)
            } else {
                val whisperModelFile = modelManager.getModelDir(VoiceConstants.ENGINE_WHISPER)
                if (!whisperEngine.loadModel(whisperModelFile)) {
                    isSessionActive = false
                    try { audioInput.close() } catch (_: Exception) {}
                    callback.onError(VoiceConstants.VOICE_ERROR_MODEL_INVALID, "Failed to initialize Whisper model")
                    return
                }
                whisperEngine.startSession(audioInput, wrappedCallback, config)
            }
        }

        override fun stopSession() {
            enforceHost()
            isSessionActive = false
        }

        override fun cancelSession() {
            enforceHost()
            whisperEngine.cancelSession()
            parakeetEngine.cancelSession()
            isSessionActive = false
        }

        override fun release() {
            enforceHost()
            whisperEngine.releaseContext()
            parakeetEngine.unloadModel()
            isSessionActive = false
        }
    }

    override fun onCreate() {
        super.onCreate()
        whisperEngine = WhisperEngine()
        parakeetEngine = ParakeetEngine(applicationContext)
        modelManager = ModelManager(applicationContext) { engineType ->
            when (engineType) {
                VoiceConstants.ENGINE_PARAKEET -> parakeetEngine.unloadModel()
                VoiceConstants.ENGINE_WHISPER -> whisperEngine.releaseContext()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onDestroy() {
        super.onDestroy()
        whisperEngine.releaseContext()
        parakeetEngine.unloadModel()
        parakeetEngine.close()
    }

    companion object {
        private const val TAG = "VoiceEngineService"
    }
}
