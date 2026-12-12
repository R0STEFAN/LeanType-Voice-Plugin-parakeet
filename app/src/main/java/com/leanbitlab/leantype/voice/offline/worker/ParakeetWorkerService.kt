// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.worker

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.leanbitlab.leantype.voice.offline.IParakeetWorker
import com.leanbitlab.leantype.voice.offline.engine.ParakeetWorkerEngine

/**
 * Dedicated process for transcribe.cpp, mirroring Voxtype's gguf-worker
 * isolation: transcribe.cpp and whisper.cpp each bundle their own ggml copy
 * and cannot share a process. Declared with `android:process=":parakeet"` in
 * the manifest and not exported; only the main plugin process binds to it.
 * If the system kills this process under memory pressure, the main process
 * simply rebinds and the model reloads on the next session.
 */
class ParakeetWorkerService : Service() {

    private val engine = ParakeetWorkerEngine()

    private val binder = object : IParakeetWorker.Stub() {
        override fun loadModel(modelPath: String?, threads: Int): Boolean {
            if (modelPath.isNullOrEmpty()) return false
            return engine.loadModel(modelPath, threads)
        }

        override fun transcribePcmFile(
            pcmPath: String?,
            modelPath: String?,
            language: String?,
            threads: Int
        ): String {
            if (pcmPath.isNullOrEmpty() || modelPath.isNullOrEmpty()) return ""
            return engine.transcribePcmFile(pcmPath, modelPath, language, threads)
        }

        override fun unloadModel() {
            engine.unloadModel()
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        engine.unloadModel()
        super.onDestroy()
    }
}
