// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.engine

import android.util.Log

/**
 * JNI bridge to libparakeet_jni (transcribe.cpp). This object must only be
 * touched in the dedicated :parakeet worker process: loading the library in
 * the main plugin process would put transcribe.cpp's ggml next to
 * whisper.cpp's ggml, which the two engines cannot share.
 */
object ParakeetNative {
    private const val TAG = "ParakeetNative"
    private var isLoaded = false

    val isCpuSupported: Boolean = CpuSupport.isSupported()

    init {
        if (!isCpuSupported) {
            Log.e(TAG, "Not loading parakeet_jni: ${CpuSupport.UNSUPPORTED_MESSAGE}")
        } else try {
            System.loadLibrary("parakeet_jni")
            isLoaded = true
            Log.i(TAG, "parakeet_jni native library loaded successfully")
        } catch (e: UnsatisfiedLinkError) {
            // armeabi-v7a builds ship no Parakeet library (see CMakeLists.txt)
            Log.e(TAG, "Failed to load parakeet_jni library", e)
            isLoaded = false
        }
    }

    fun isNativeLoaded(): Boolean = isLoaded

    external fun nativeOpen(modelPath: String, threads: Int): Long
    external fun nativeClose(handle: Long)
    external fun nativeTranscribe(handle: Long, pcmData: FloatArray, language: String?): String
}
