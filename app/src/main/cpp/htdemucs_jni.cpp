#include "gguf_backend.h"
#include "htdemucs/htdemucs.h"

#include <android/log.h>
#include <jni.h>

#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

void freeBackend(ggml_backend_t backend) noexcept {
    if (!backend) return;
    // Vulkan DeviceLostError 뒤 정리 시 동기화 예외가 소멸자를 뚫고 프로세스를 종료하지 않게 막는다.
    try {
        ggml_backend_free(backend);
    } catch (...) {
    }
}

using Backend = std::unique_ptr<ggml_backend, decltype(&freeBackend)>;

Backend openBackend(int kind, int threads) {
    return Backend(OpenGgufBackend(kind, threads), freeBackend);
}

struct Session {
    Backend backend;
    st::HTDemucs engine;
    std::vector<float> input;
    std::vector<float> output;

    Session(const std::string& path, int segment, int backendKind, int threads)
        : backend(openBackend(backendKind, threads)),
          engine(path, backend.get(), segment),
          input(static_cast<size_t>(segment) * 2),
          output(input.size() * engine.stem_count()) {}
};

Session* sessionFrom(jlong handle) {
    return reinterpret_cast<Session*>(handle);
}

void throwIllegalState(JNIEnv* env, const char* message) {
    if (env->ExceptionCheck()) return;
    auto type = env->FindClass("java/lang/IllegalStateException");
    if (type) {
        env->ThrowNew(type, message);
        env->DeleteLocalRef(type);
    }
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_bandmr_app_separation_DemucsGgufNative_nativeOpen(
        JNIEnv* env, jclass, jstring path, jint segment, jint backend, jint threads) {
    if (!path) {
        throwIllegalState(env, "Model path is null");
        return 0;
    }
    const char* pathBytes = env->GetStringUTFChars(path, nullptr);
    if (!pathBytes) return 0;
    std::string modelPath(pathBytes);
    env->ReleaseStringUTFChars(path, pathBytes);
    try {
        return reinterpret_cast<jlong>(new Session(modelPath, segment, backend, threads));
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "Failed to open Demucs GGUF");
    }
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bandmr_app_separation_DemucsGgufNative_nativeGetNumStems(JNIEnv*, jclass, jlong handle) {
    auto* session = sessionFrom(handle);
    return session ? session->engine.stem_count() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bandmr_app_separation_DemucsGgufNative_nativeGetSampleRate(JNIEnv*, jclass, jlong handle) {
    auto* session = sessionFrom(handle);
    return session ? session->engine.sample_rate() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bandmr_app_separation_DemucsGgufNative_nativeProcessChunk(
        JNIEnv* env, jclass, jlong handle, jfloatArray input, jfloatArray output) {
    auto* session = sessionFrom(handle);
    if (!session || !input || !output) {
        throwIllegalState(env, "Missing Demucs session or audio buffer");
        return 0;
    }

    const auto inputSize = static_cast<jsize>(session->input.size());
    const auto outputSize = static_cast<jsize>(session->output.size());
    if (env->GetArrayLength(input) != inputSize || env->GetArrayLength(output) != outputSize) {
        throwIllegalState(env, "Unexpected Demucs audio buffer size");
        return 0;
    }
    try {
        env->GetFloatArrayRegion(input, 0, inputSize, session->input.data());
        if (env->ExceptionCheck()) return 0;
        session->engine.process(session->input.data(), session->output.data());
        env->SetFloatArrayRegion(output, 0, outputSize, session->output.data());
        return env->ExceptionCheck() ? 0 : outputSize;
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "Demucs GGUF inference failed");
    }
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_bandmr_app_separation_DemucsGgufNative_nativeClose(JNIEnv*, jclass, jlong handle) {
    try {
        delete sessionFrom(handle);
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, "DemucsGgufNative", "nativeClose failed: %s", e.what());
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, "DemucsGgufNative", "nativeClose failed with unknown error");
    }
}
