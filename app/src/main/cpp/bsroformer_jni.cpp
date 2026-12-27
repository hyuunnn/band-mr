#include "bs_roformer/inference.h"
#include "gguf_backend.h"
#include <android/log.h>
#include <jni.h>
#include <cstddef>
#include <cstdint>
#include <exception>
#include <string>
#include <vector>

namespace {
constexpr const char* kTag = "BsRoformerNative";

struct Session {
    Inference engine;
    std::vector<float> input;
    std::vector<float> output;

    Session(const std::string& model_path, int backend_kind, int num_threads)
        : engine(model_path, backend_kind, num_threads) {}
};

void ThrowIllegalState(JNIEnv* env, const char* msg) {
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls != nullptr) {
        env->ThrowNew(cls, msg != nullptr ? msg : "Native BS-Roformer error");
        env->DeleteLocalRef(cls);
    }
}

Session* FromHandle(jlong handle) {
    return reinterpret_cast<Session*>(static_cast<intptr_t>(handle));
}
} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_bandmr_app_separation_BsRoformerNative_nativeOpen(
    JNIEnv* env,
    jclass,
    jstring jModelPath,
    jint jBackend,
    jint jNumThreads
) {
    if (jModelPath == nullptr) {
        ThrowIllegalState(env, "Model path is null");
        return 0;
    }
    const char* pathChars = env->GetStringUTFChars(jModelPath, nullptr);
    if (pathChars == nullptr) {
        ThrowIllegalState(env, "Failed to read model path string");
        return 0;
    }
    std::string modelPath(pathChars);
    env->ReleaseStringUTFChars(jModelPath, pathChars);
    try {
        auto* session = new Session(modelPath, static_cast<int>(jBackend), static_cast<int>(jNumThreads));
        __android_log_print(
            ANDROID_LOG_INFO, kTag,
            "Opened BS-Roformer GGUF: backend=%s stems=%d sr=%d",
            session->engine.GetBackendName(), session->engine.GetNumStems(), session->engine.GetSampleRate()
        );
        return static_cast<jlong>(reinterpret_cast<intptr_t>(session));
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "nativeOpen failed: %s", e.what());
        ThrowIllegalState(env, e.what());
        return 0;
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "nativeOpen failed with unknown error");
        ThrowIllegalState(env, "Unknown native error opening BS-Roformer model");
        return 0;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_bandmr_app_separation_GgufNativeLibrary_nativeOpenClAvailable(JNIEnv*, jclass) {
    return IsGgufOpenClAvailable() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_bandmr_app_separation_GgufNativeLibrary_nativeHexagonAvailable(JNIEnv*, jclass) {
    return IsGgufHexagonAvailable() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_bandmr_app_separation_BsRoformerNative_nativeGetNumStems(JNIEnv*, jclass, jlong handle) {
    Session* session = FromHandle(handle);
    return session != nullptr ? static_cast<jint>(session->engine.GetNumStems()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_bandmr_app_separation_BsRoformerNative_nativeGetSampleRate(JNIEnv*, jclass, jlong handle) {
    Session* session = FromHandle(handle);
    return session != nullptr ? static_cast<jint>(session->engine.GetSampleRate()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_bandmr_app_separation_BsRoformerNative_nativeProcessChunk(
    JNIEnv* env,
    jclass,
    jlong handle,
    jfloatArray jInputInterleaved,
    jfloatArray jOutputStems
) {
    Session* session = FromHandle(handle);
    if (session == nullptr) {
        ThrowIllegalState(env, "BS-Roformer engine is closed");
        return 0;
    }
    if (jInputInterleaved == nullptr || jOutputStems == nullptr) {
        ThrowIllegalState(env, "Input or output buffer is null");
        return 0;
    }

    const jsize inLen = env->GetArrayLength(jInputInterleaved);
    const jsize outCapacity = env->GetArrayLength(jOutputStems);
    if (inLen <= 0 || (inLen % 2) != 0) {
        ThrowIllegalState(env, "Input length must be a positive even number (interleaved stereo)");
        return 0;
    }

    const int numStems = session->engine.GetNumStems();
    if (numStems <= 0 || outCapacity < 0 ||
        static_cast<size_t>(inLen) > static_cast<size_t>(outCapacity) / static_cast<size_t>(numStems)) {
        ThrowIllegalState(env, "Output buffer too small for separated stems");
        return 0;
    }
    const size_t expectedOut = static_cast<size_t>(inLen) * static_cast<size_t>(numStems);

    try {
        session->input.resize(static_cast<size_t>(inLen));
        env->GetFloatArrayRegion(jInputInterleaved, 0, inLen, session->input.data());
        if (env->ExceptionCheck()) return 0;

        session->output.resize(expectedOut);
        const size_t written = session->engine.ProcessChunkInto(
            session->input.data(), session->input.size(),
            session->output.data(), session->output.size()
        );
        if (written > session->output.size()) {
            ThrowIllegalState(env, "Output buffer too small for separated stems");
            return 0;
        }
        if (written > 0) {
            env->SetFloatArrayRegion(jOutputStems, 0, static_cast<jsize>(written), session->output.data());
            if (env->ExceptionCheck()) return 0;
        }
        return static_cast<jsize>(written);
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "nativeProcessChunk failed: %s", e.what());
        ThrowIllegalState(env, e.what());
        return 0;
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "nativeProcessChunk failed with unknown error");
        ThrowIllegalState(env, "Unknown native error during BS-Roformer inference");
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_bandmr_app_separation_BsRoformerNative_nativeClose(JNIEnv*, jclass, jlong handle) {
    delete FromHandle(handle);
}

} // extern "C"
