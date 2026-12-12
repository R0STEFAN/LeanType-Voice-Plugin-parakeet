// SPDX-License-Identifier: MIT
// JNI bridge to transcribe.cpp (https://github.com/handy-computer/transcribe.cpp, tag v0.6.0)
// for Parakeet GGUF models (general.architecture == "parakeet", stt.* KV schema).
//
// This library is loaded only in the dedicated :parakeet worker process
// (ParakeetWorkerService). transcribe.cpp bundles its own copy of ggml, which
// must not be linked into the main plugin process next to whisper.cpp's ggml.
#include <jni.h>
#include <string>
#include <mutex>
#include <android/log.h>
#include "transcribe.h"

#define TAG "ParakeetJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

void parakeet_android_log_callback(transcribe_log_level level, const char *msg, void *) {
    if (msg == nullptr) return;
    int android_level = ANDROID_LOG_INFO;
    if (level == TRANSCRIBE_LOG_LEVEL_ERROR) android_level = ANDROID_LOG_ERROR;
    else if (level == TRANSCRIBE_LOG_LEVEL_WARN) android_level = ANDROID_LOG_WARN;
    else if (level == TRANSCRIBE_LOG_LEVEL_DEBUG) android_level = ANDROID_LOG_DEBUG;
    __android_log_print(android_level, "ParakeetNativeLog", "%s", msg);
}

std::once_flag backends_once;

void ensure_backends() {
    std::call_once(backends_once, []() {
        transcribe_log_set(parakeet_android_log_callback, nullptr);
        transcribe_status st = transcribe_init_backends_default();
        if (st != TRANSCRIBE_OK) {
            LOGE("transcribe_init_backends_default failed: %s", transcribe_status_string(st));
        } else {
            LOGI("transcribe backends ready, version %s (%s)",
                 transcribe_version(), transcribe_version_commit());
        }
    });
}

struct ParakeetHandle {
    transcribe_model *model = nullptr;
    transcribe_session *session = nullptr;
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_leanbitlab_leantype_voice_offline_engine_ParakeetNative_nativeOpen(
        JNIEnv *env, jobject /* this */, jstring model_path, jint threads) {
    if (model_path == nullptr) {
        LOGE("Model path is null");
        return 0;
    }
    ensure_backends();

    const char *path = env->GetStringUTFChars(model_path, nullptr);
    LOGI("Opening Parakeet model: %s (threads=%d)", path, (int)threads);

    auto *handle = new ParakeetHandle();
    transcribe_status st = transcribe_model_load_file(path, nullptr, &handle->model);
    env->ReleaseStringUTFChars(model_path, path);
    if (st != TRANSCRIBE_OK || handle->model == nullptr) {
        LOGE("transcribe_model_load_file failed: %s", transcribe_status_string(st));
        delete handle;
        return 0;
    }
    const char *arch = transcribe_model_arch_string(handle->model);
    const char *variant = transcribe_model_variant_string(handle->model);
    LOGI("Parakeet model loaded: arch=%s variant=%s backend=%s",
         arch ? arch : "?", variant ? variant : "?", transcribe_model_backend(handle->model));

    transcribe_session_params sparams;
    transcribe_session_params_init(&sparams);
    if (threads > 0) sparams.n_threads = threads;
    st = transcribe_session_init(handle->model, threads > 0 ? &sparams : nullptr, &handle->session);
    if (st != TRANSCRIBE_OK || handle->session == nullptr) {
        LOGE("transcribe_session_init failed: %s", transcribe_status_string(st));
        transcribe_model_free(handle->model);
        delete handle;
        return 0;
    }
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_com_leanbitlab_leantype_voice_offline_engine_ParakeetNative_nativeClose(
        JNIEnv * /* env */, jobject /* this */, jlong handle_ptr) {
    if (handle_ptr == 0) return;
    auto *handle = reinterpret_cast<ParakeetHandle *>(handle_ptr);
    if (handle->session != nullptr) transcribe_session_free(handle->session);
    if (handle->model != nullptr) transcribe_model_free(handle->model);
    delete handle;
}

JNIEXPORT jstring JNICALL
Java_com_leanbitlab_leantype_voice_offline_engine_ParakeetNative_nativeTranscribe(
        JNIEnv *env, jobject /* this */, jlong handle_ptr,
        jfloatArray pcm_data, jstring language) {
    if (handle_ptr == 0 || pcm_data == nullptr) {
        return env->NewStringUTF("");
    }
    auto *handle = reinterpret_cast<ParakeetHandle *>(handle_ptr);
    jsize len = env->GetArrayLength(pcm_data);
    if (len <= 0) {
        return env->NewStringUTF("");
    }
    jfloat *samples = env->GetFloatArrayElements(pcm_data, nullptr);

    const char *lang_str = nullptr;
    if (language != nullptr) {
        lang_str = env->GetStringUTFChars(language, nullptr);
    }

    // Try the requested language hint first; some Parakeet variants are
    // English-only and reject hints they do not advertise (e.g. "de" on an
    // English model). On that specific error, retry with auto-detection,
    // which multilingual variants accept and English-only ones ignore.
    transcribe_run_params params;
    transcribe_run_params_init(&params);
    params.language = (lang_str != nullptr && std::string(lang_str) != "auto") ? lang_str : nullptr;
    transcribe_status st = transcribe_run(handle->session, samples, len, &params);
    if (st == TRANSCRIBE_ERR_UNSUPPORTED_LANGUAGE && params.language != nullptr) {
        LOGI("Language hint '%s' not supported by this model, retrying with auto-detect", lang_str);
        params.language = nullptr;
        st = transcribe_run(handle->session, samples, len, &params);
    }

    LOGI("transcribe_run completed with code %d (%s), samples=%d", (int)st,
         transcribe_status_string(st), (int)len);

    if (lang_str != nullptr) {
        env->ReleaseStringUTFChars(language, lang_str);
    }
    env->ReleaseFloatArrayElements(pcm_data, samples, JNI_ABORT);

    if (st != TRANSCRIBE_OK) {
        LOGE("transcribe_run failed: %s", transcribe_status_string(st));
        return env->NewStringUTF("");
    }
    const char *text = transcribe_full_text(handle->session);
    return env->NewStringUTF(text != nullptr ? text : "");
}

} // extern "C"
