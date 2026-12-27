#include "gguf_backend.h"

#include <android/log.h>
#include <ggml.h>
#include <ggml-alloc.h>
#include <ggml-backend.h>
#include <jni.h>

#include <cmath>
#include <cstdlib>
#include <exception>
#include <string>
#include <vector>

namespace {
constexpr const char* kTag = "HexSmoke";
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bandmr_hexsmoke_MainActivity_nativeProbeHexagon(
    JNIEnv* env, jclass, jstring jDspDir) {
    try {
        if (jDspDir != nullptr) {
            const char* dir = env->GetStringUTFChars(jDspDir, nullptr);
            if (dir) {
                setenv("GGML_HEXAGON_LIBHTP_DIR", dir, 1);
                setenv("ADSP_LIBRARY_PATH", dir, 1);
                setenv("CDSP_LIBRARY_PATH", dir, 1);
                __android_log_print(ANDROID_LOG_INFO, kTag, "Set GGML_HEXAGON_LIBHTP_DIR=%s", dir);
                env->ReleaseStringUTFChars(jDspDir, dir);
            }
        }

        ggml_backend_t backend = OpenGgufBackend(kGgufBackendHexagon, 4);
        const char* name = ggml_backend_name(backend);

        // Execute a real 1-op graph (F32 add of 64 elements) on HTP to verify full FastRPC + DSP skel execution.
        const size_t meta_size = 64 * ggml_tensor_overhead() + ggml_graph_overhead();
        ggml_context* ctx = ggml_init({meta_size, nullptr, true});
        ggml_tensor* a = ggml_new_tensor_1d(ctx, GGML_TYPE_F32, 64);
        ggml_tensor* b = ggml_new_tensor_1d(ctx, GGML_TYPE_F32, 64);
        ggml_set_input(a);
        ggml_set_input(b);
        ggml_tensor* c = ggml_add(ctx, a, b);
        ggml_set_output(c);

        ggml_cgraph* gf = ggml_new_graph(ctx);
        ggml_build_forward_expand(gf, c);

        const bool supported = ggml_backend_supports_op(backend, c);
        ggml_gallocr_t allocr = ggml_gallocr_new(ggml_backend_get_default_buffer_type(backend));
        const bool alloc_ok = allocr && ggml_gallocr_alloc_graph(allocr, gf);

        std::vector<float> va(64, 1.25f), vb(64, 2.75f), vc(64, 0.0f);
        ggml_status st = GGML_STATUS_FAILED;
        if (supported && alloc_ok) {
            ggml_backend_tensor_set(a, va.data(), 0, sizeof(float) * 64);
            ggml_backend_tensor_set(b, vb.data(), 0, sizeof(float) * 64);
            st = ggml_backend_graph_compute(backend, gf);
            if (st == GGML_STATUS_SUCCESS) {
                ggml_backend_tensor_get(c, vc.data(), 0, sizeof(float) * 64);
            }
        }

        float max_err = 0.0f;
        for (float v : vc) {
            max_err = std::max(max_err, std::fabs(v - 4.0f));
        }

        if (allocr) ggml_gallocr_free(allocr);
        ggml_free(ctx);
        ggml_backend_free(backend);

        char buf[256];
        std::snprintf(buf, sizeof(buf),
                      "OK:backend=%s supported=%d alloc=%d status=%d out0=%.3f max_err=%.6f",
                      name ? name : "unknown", supported ? 1 : 0, alloc_ok ? 1 : 0,
                      static_cast<int>(st), vc[0], max_err);
        __android_log_print(ANDROID_LOG_INFO, kTag, "Probe result: %s", buf);
        return env->NewStringUTF(buf);
    } catch (const std::exception& e) {
        std::string err = std::string("ERR:") + e.what();
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Probe failed: %s", err.c_str());
        return env->NewStringUTF(err.c_str());
    }
}
