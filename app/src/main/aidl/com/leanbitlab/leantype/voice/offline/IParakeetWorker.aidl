// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline;

/**
 * Internal contract between the main plugin process and the :parakeet worker
 * process hosting transcribe.cpp. Audio crosses as a little-endian s16 PCM
 * file in the app cache: a 30-minute utterance far exceeds Binder's ~1 MB
 * transaction limit, and both processes share the app sandbox.
 */
interface IParakeetWorker {
    boolean loadModel(String modelPath, int threads);
    String transcribePcmFile(String pcmPath, String modelPath, String language, int threads);
    void unloadModel();
}
