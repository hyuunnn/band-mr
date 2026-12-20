#include "bs_roformer/inference.h"
#include "gguf_backend.h"
#include <android/log.h>
#include <jni.h>
#include <cstdint>
#include <exception>
#include <string>
#include <vector>

namespace {
constexpr const char* kTag = "BsRoformerNative";

void ThrowIllegalState(JNIEnv* env, const char* msg) {
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls != nullptr) {
        env->ThrowNew(cls, msg != nullptr ? msg : "Native BS-Roformer error");
        env->DeleteLocalRef(cls);
    }
}

Inference* FromHandle(jlong handle) {
    return reinterpret_cast<Inference*>(static_cast<intptr_t>(handle));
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
        auto* engine = new Inference(modelPath, static_cast<int>(jBackend), static_cast<int>(jNumThreads));
        __android_log_print(
            ANDROID_LOG_INFO, kTag,
            "Opened BS-Roformer GGUF: backend=%s stems=%d sr=%d",
            engine->GetBackendName(), engine->GetNumStems(), engine->GetSampleRate()
        );
        return static_cast<jlong>(reinterpret_cast<intptr_t>(engine));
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

JNIEXPORT jint JNICALL
Java_com_bandmr_app_separation_BsRoformerNative_nativeGetNumStems(JNIEnv*, jclass, jlong handle) {
    Inference* engine = FromHandle(handle);
    return engine != nullptr ? static_cast<jint>(engine->GetNumStems()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_bandmr_app_separation_BsRoformerNative_nativeGetSampleRate(JNIEnv*, jclass, jlong handle) {
    Inference* engine = FromHandle(handle);
    return engine != nullptr ? static_cast<jint>(engine->GetSampleRate()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_bandmr_app_separation_BsRoformerNative_nativeProcessChunk(
    JNIEnv* env,
    jclass,
    jlong handle,
    jfloatArray jInputInterleaved,
    jfloatArray jOutputStems
) {
    Inference* engine = FromHandle(handle);
    if (engine == nullptr) {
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

    try {
        std::vector<float> input(static_cast<size_t>(inLen));
        env->GetFloatArrayRegion(jInputInterleaved, 0, inLen, input.data());
        if (env->ExceptionCheck()) return 0;

        std::vector<std::vector<float>> stems = engine->ProcessChunk(input);
        jsize offset = 0;
        for (const auto& stem : stems) {
            if (stem.size() > static_cast<size_t>(outCapacity - offset)) {
                ThrowIllegalState(env, "Output buffer too small for separated stems");
                return 0;
            }
            const jsize stemLen = static_cast<jsize>(stem.size());
            if (stemLen > 0) {
                env->SetFloatArrayRegion(jOutputStems, offset, stemLen, stem.data());
                if (env->ExceptionCheck()) return 0;
                offset += stemLen;
            }
        }
        return offset;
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
    Inference* engine = FromHandle(handle);
    if (engine != nullptr) {
        try {
            delete engine;
        } catch (const std::exception& e) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "nativeClose failed: %s", e.what());
        } catch (...) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "nativeClose failed with unknown error");
        }
    }
}

} // extern "C"
