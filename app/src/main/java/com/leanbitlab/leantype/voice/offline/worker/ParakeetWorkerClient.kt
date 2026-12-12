// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.worker

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.leanbitlab.leantype.voice.offline.IParakeetWorker
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Main-process client for [ParakeetWorkerService]. All blocking calls must
 * run off the main thread (they run on the audio/model executors, or on the
 * host binder thread during loadModel, exactly like the Whisper load does).
 * A dead worker (killed for memory) is rebound transparently on next use.
 */
class ParakeetWorkerClient(context: Context) {

    private val appContext = context.applicationContext

    @Volatile private var binder: IParakeetWorker? = null
    @Volatile private var bindRequested = false
    private var bindLatch = CountDownLatch(1)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binder = IParakeetWorker.Stub.asInterface(service)
            bindLatch.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binder = null
            synchronized(this@ParakeetWorkerClient) {
                bindRequested = false
                bindLatch = CountDownLatch(1)
            }
        }
    }

    fun loadModel(modelPath: String, threads: Int): Boolean {
        return callWithRetry(default = false) { it.loadModel(modelPath, threads) }
    }

    fun transcribePcmFile(pcmPath: String, modelPath: String, language: String?, threads: Int): String {
        return callWithRetry(default = "") {
            it.transcribePcmFile(pcmPath, modelPath, language, threads) ?: ""
        }
    }

    fun unloadModel() {
        // Never bind just to unload: an unbound worker holds no model.
        try {
            binder?.unloadModel()
        } catch (e: RemoteException) {
            Log.w(TAG, "Worker died during unload, will rebind on next use", e)
            clearBinding()
        }
    }

    fun close() {
        synchronized(this) {
            if (bindRequested) {
                try {
                    appContext.unbindService(connection)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Service not registered on unbind", e)
                }
                bindRequested = false
            }
            binder = null
        }
    }

    private fun <T> callWithRetry(default: T, block: (IParakeetWorker) -> T): T {
        repeat(2) { attempt ->
            val service = ensureBound() ?: return default
            try {
                return block(service)
            } catch (e: RemoteException) {
                Log.w(TAG, "Parakeet worker call failed (attempt ${attempt + 1}), rebinding", e)
                clearBinding()
            } catch (e: Exception) {
                Log.e(TAG, "Parakeet worker call failed", e)
                return default
            }
        }
        return default
    }

    private fun ensureBound(): IParakeetWorker? {
        binder?.let { return it }
        val latch = synchronized(this) {
            if (bindRequested) {
                bindLatch
            } else {
                bindRequested = true
                bindLatch = CountDownLatch(1)
                val intent = Intent().setComponent(
                    ComponentName(appContext, WORKER_SERVICE_CLASS)
                )
                val started = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                if (!started) {
                    bindRequested = false
                    Log.e(TAG, "bindService to Parakeet worker was refused")
                    return null
                }
                bindLatch
            }
        }
        val connected = try {
            latch.await(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!connected) {
            Log.e(TAG, "Timed out waiting for Parakeet worker to bind")
            clearBinding()
            return null
        }
        return binder
    }

    private fun clearBinding() {
        synchronized(this) {
            binder = null
            if (bindRequested) {
                try {
                    appContext.unbindService(connection)
                } catch (_: IllegalArgumentException) {
                }
                bindRequested = false
            }
            bindLatch = CountDownLatch(1)
        }
    }

    companion object {
        private const val TAG = "ParakeetWorkerClient"
        private const val BIND_TIMEOUT_SECONDS = 20L

        // Referenced by name so the main process never loads the worker
        // service class (and with it anything near the native library).
        private const val WORKER_SERVICE_CLASS =
            "com.leanbitlab.leantype.voice.offline.worker.ParakeetWorkerService"
    }
}
