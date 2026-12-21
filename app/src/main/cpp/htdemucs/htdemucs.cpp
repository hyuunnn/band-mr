// HTDemucs inference graph adapted from stems.cpp (MIT).
// See the root THIRD_PARTY_NOTICES.md for attribution.
//
// Tensor layout conventions:
//
//   frequency branch  [T, F, C]  (ggml ne; memory-identical to torch's (C, F, T))
//   time branch       [L, 1, C]  (memory-identical to torch's (C, L))
//   transformer       [D, N]     tokens in torch's (t1 fr) order, D fastest
//
// Every convolution is a 2D im2col + matmul in F32 (the converter writes Conv1d kernels with a
// unit height), so the frequency branch's (8, 1) kernels, the time branch's 1D kernels and the
// DConv residuals share one code path. Transposed convolutions are a matmul followed by an
// explicit overlap-add of the two stride-sized halves of each kernel (K == 2 * stride holds for
// every HTDemucs layer), which avoids CONV_TRANSPOSE. The overlap-add uses ROLL, which ggml
// OpenCL lacks, so this graph runs on Vulkan and CPU only.
// Matmuls request FP32 accumulation for both storage precisions.
#include "htdemucs.h"

#include "gguf_model.h"
#include "stft.h"

#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <exception>
#include <stdexcept>
#include <thread>

namespace st {

namespace {

constexpr int kDepth = 4;
constexpr int kNfft = 4096;
constexpr int kHop = kNfft / 4;
constexpr int kKernel = 8;
constexpr int kStride = 4;
constexpr int kHeads = 8;
constexpr int kLayers = 5;
constexpr float kEps = 1e-5f;

struct Graph {
    ggml_context* ctx = nullptr;
    ggml_cgraph* gf = nullptr;
    ggml_gallocr_t alloc = nullptr;
    ggml_tensor* in_x = nullptr;     // [T, F, 2*C] normalised CaC spectrogram
    ggml_tensor* in_xt = nullptr;    // [L, 1, C]   normalised waveform
    ggml_tensor* pos2d = nullptr;    // [D, F'*T]
    ggml_tensor* pos1d = nullptr;    // [D, L']
    ggml_tensor* out_x = nullptr;    // [T, F, S*2*C]
    ggml_tensor* out_xt = nullptr;   // [L, 1, S*C]
    // Re-uploaded before every compute: the allocator reuses an input's memory once its last
    // consumer has run, so a constant set once at build time is garbage on the second segment.
    std::vector<float> pos2d_data, pos1d_data;
    ~Graph() {
        if (alloc) ggml_gallocr_free(alloc);
        if (ctx) ggml_free(ctx);
    }
};

// ---------------------------------------------------------------------------------------------
// Graph building blocks

struct Builder {
    ggml_context* ctx;
    const GgufModel& m;
    std::string pfx;

    ggml_tensor* W(const std::string& n) const { return m.get(pfx + n); }

    // x: [W, H, IC] (or [W, H, IC, N]); k: [KW, KH, IC, OC] -> [OW, OH, OC(, N)]
    ggml_tensor* conv2d(ggml_tensor* k, ggml_tensor* x, int s0, int s1, int p0, int p1,
                        int d0 = 1, int d1 = 1, ggml_tensor* bias = nullptr) {
        ggml_tensor* im = ggml_im2col(ctx, k, x, s0, s1, p0, p1, d0, d1, true, GGML_TYPE_F32);
        // im: [IC*KH*KW, OW, OH, N]
        ggml_tensor* y = ggml_mul_mat(ctx,
            ggml_reshape_2d(ctx, im, im->ne[0], im->ne[1] * im->ne[2] * im->ne[3]),
            ggml_reshape_2d(ctx, k, k->ne[0] * k->ne[1] * k->ne[2], k->ne[3]));
        ggml_prec_set_acc(y, GGML_PREC_F32);
        // y: [OW*OH*N, OC]
        if (im->ne[3] == 1) {
            y = ggml_reshape_3d(ctx, y, im->ne[1], im->ne[2], k->ne[3]);
        } else {
            y = ggml_reshape_4d(ctx, y, im->ne[1], im->ne[2], im->ne[3], k->ne[3]);
            y = ggml_cont(ctx, ggml_permute(ctx, y, 0, 1, 3, 2));
        }
        if (bias) y = ggml_add(ctx, y, bias);
        return y;
    }

    // GLU over the channel axis (ne2) of [W, H, 2C].
    ggml_tensor* glu(ggml_tensor* x) {
        const int64_t c = x->ne[2] / 2;
        ggml_tensor* a = ggml_view_3d(ctx, x, x->ne[0], x->ne[1], c, x->nb[1], x->nb[2], 0);
        ggml_tensor* b = ggml_view_3d(ctx, x, x->ne[0], x->ne[1], c, x->nb[1], x->nb[2], c * x->nb[2]);
        return ggml_mul(ctx, a, ggml_sigmoid(ctx, b));
    }

    // GroupNorm(1, C) applied to each row h of [W, H, C] independently over (W, C) — torch
    // folds H into the batch before these norms (the DConv reshape), so this is that.
    ggml_tensor* group_norm_rows(ggml_tensor* x, ggml_tensor* w, ggml_tensor* b) {
        const int64_t W_ = x->ne[0], H = x->ne[1], C = x->ne[2];
        ggml_tensor* y;
        if (H == 1) {
            y = ggml_group_norm(ctx, ggml_reshape_4d(ctx, x, W_, 1, C, 1), 1, kEps);
            y = ggml_reshape_3d(ctx, y, W_, 1, C);
        } else {
            ggml_tensor* p = ggml_cont(ctx, ggml_permute(ctx, x, 0, 2, 1, 3));   // [W, C, H]
            // One group per row h: the same norm as 1 group over [W, C, 1, H], but Metal's
            // group_norm ignores ne3, so the rows go on ne2.
            y = ggml_group_norm(ctx, p, (int)H, kEps);
            y = ggml_cont(ctx, ggml_permute(ctx, y, 0, 2, 1, 3));                  // [W, H, C]
        }
        return ggml_add(ctx, ggml_mul(ctx, y, w), b);
    }

    // DConv: two dilated residual branches along W, rows of H independent.
    ggml_tensor* dconv(const std::string& p, ggml_tensor* x) {
        for (int d = 0; d < 2; d++) {
            const std::string l = p + ".dconv.layers." + std::to_string(d);
            const int dil = 1 << d;
            ggml_tensor* h = conv2d(W(l + ".0.weight"), x, 1, 1, dil, 0, dil, 1, W(l + ".0.bias"));
            h = ggml_gelu_erf(ctx, group_norm_rows(h, W(l + ".1.weight"), W(l + ".1.bias")));
            h = conv2d(W(l + ".3.weight"), h, 1, 1, 0, 0, 1, 1, W(l + ".3.bias"));
            h = glu(group_norm_rows(h, W(l + ".4.weight"), W(l + ".4.bias")));
            x = ggml_add(ctx, x, ggml_mul(ctx, h, W(l + ".6.scale")));
        }
        return x;
    }

    // HEncLayer. freq: [T, F, C] with an (8, 1) kernel over F; time: [L, 1, C].
    ggml_tensor* encoder(const std::string& p, ggml_tensor* x, bool freq) {
        ggml_tensor* y;
        if (freq) {
            y = conv2d(W(p + ".conv.weight"), x, 1, kStride, 0, kKernel / 4, 1, 1, W(p + ".conv.bias"));
        } else {
            const int64_t le = x->ne[0];
            if (le % kStride) x = ggml_pad(ctx, x, (int)(kStride - le % kStride), 0, 0, 0);
            y = conv2d(W(p + ".conv.weight"), x, kStride, 1, kKernel / 4, 0, 1, 1, W(p + ".conv.bias"));
        }
        y = ggml_gelu_erf(ctx, y);
        y = dconv(p, y);
        y = conv2d(W(p + ".rewrite.weight"), y, 1, 1, 0, 0, 1, 1, W(p + ".rewrite.bias"));
        return glu(y);
    }

    // ConvTranspose with K == 2*stride along axis `ax` (0 = W / time, 1 = H / freq) of
    // [W, H, IC]; weight is the converter's matmul layout ne [IC, OC*K].
    ggml_tensor* conv_tr(ggml_tensor* x, ggml_tensor* wmm, ggml_tensor* bias, int ax) {
        const int64_t W_ = x->ne[0], H = x->ne[1], IC = x->ne[2];
        const int64_t OC = wmm->ne[1] / kKernel;
        ggml_tensor* xp = ggml_cont(ctx, ggml_permute(ctx, x, 1, 2, 0, 3));         // [IC, W, H]
        ggml_tensor* y = ggml_mul_mat(ctx, ggml_reshape_2d(ctx, xp, IC, W_ * H), wmm);
        ggml_prec_set_acc(y, GGML_PREC_F32);
        y = ggml_reshape_4d(ctx, y, W_, H, kKernel, OC);                             // [W, H, K, OC]
        auto half = [&](int k0) {
            ggml_tensor* v = ggml_view_4d(ctx, y, W_, H, kStride, OC, y->nb[1], y->nb[2], y->nb[3],
                                          (size_t)k0 * y->nb[2]);
            if (ax == 1) {   // out index along H = h*stride + k
                v = ggml_cont(ctx, ggml_permute(ctx, v, 0, 2, 1, 3));               // [W, k, H, OC]
                return ggml_reshape_3d(ctx, v, W_, kStride * H, OC);
            }
            // along W (H == 1): out index = w*stride + k
            v = ggml_cont(ctx, ggml_permute(ctx, v, 1, 2, 0, 3));                   // [k, W, H, OC]
            return ggml_reshape_3d(ctx, v, kStride * W_, H, OC);
        };
        ggml_tensor* lo = half(0);
        ggml_tensor* hi = half(kStride);
        // hi is padded on the left as pad-right-then-roll: Metal's PAD only pads on the right.
        if (ax == 1) {
            lo = ggml_pad(ctx, lo, 0, kStride, 0, 0);
            hi = ggml_roll(ctx, ggml_pad(ctx, hi, 0, kStride, 0, 0), 0, kStride, 0, 0);
        } else {
            lo = ggml_pad(ctx, lo, kStride, 0, 0, 0);
            hi = ggml_roll(ctx, ggml_pad(ctx, hi, kStride, 0, 0, 0), kStride, 0, 0, 0);
        }
        return ggml_add(ctx, ggml_add(ctx, lo, hi), bias);
    }

    // HDecLayer. length is the time branch's target length (ignored for freq).
    ggml_tensor* decoder(const std::string& p, ggml_tensor* x, ggml_tensor* skip, bool freq,
                         bool last, int64_t length) {
        x = ggml_add(ctx, x, skip);
        ggml_tensor* y = freq
            ? conv2d(W(p + ".rewrite.weight"), x, 1, 1, 1, 1, 1, 1, W(p + ".rewrite.bias"))
            : conv2d(W(p + ".rewrite.weight"), x, 1, 1, 1, 0, 1, 1, W(p + ".rewrite.bias"));
        y = dconv(p, glu(y));
        ggml_tensor* z = conv_tr(y, W(p + ".conv_tr.weight_mm"), W(p + ".conv_tr.bias"), freq ? 1 : 0);
        const int pad = kKernel / 4;
        if (freq) {
            const int64_t F = z->ne[1] - 2 * pad;
            z = ggml_view_3d(ctx, z, z->ne[0], F, z->ne[2], z->nb[1], z->nb[2], (size_t)pad * z->nb[1]);
        } else {
            z = ggml_view_3d(ctx, z, length, 1, z->ne[2], z->nb[1], z->nb[2], (size_t)pad * z->nb[0]);
        }
        z = ggml_cont(ctx, z);
        return last ? z : ggml_gelu_erf(ctx, z);
    }

    // ------------------------------------------------------------------ transformer
    ggml_tensor* layer_norm(ggml_tensor* x, const std::string& n) {
        return ggml_add(ctx, ggml_mul(ctx, ggml_norm(ctx, x, kEps), W(n + ".weight")), W(n + ".bias"));
    }
    ggml_tensor* linear(ggml_tensor* x, const std::string& n) {
        ggml_tensor* y = ggml_mul_mat(ctx, W(n + ".weight"), x);
        ggml_prec_set_acc(y, GGML_PREC_F32);
        return ggml_add(ctx, y, W(n + ".bias"));
    }
    // MyGroupNorm(1, D) on (B, N, D): one mean/var over the whole sequence.
    ggml_tensor* norm_out(ggml_tensor* x, const std::string& n) {
        ggml_tensor* y = ggml_group_norm(ctx, ggml_reshape_4d(ctx, x, x->ne[0], x->ne[1], 1, 1), 1, kEps);
        y = ggml_reshape_2d(ctx, y, x->ne[0], x->ne[1]);
        return ggml_add(ctx, ggml_mul(ctx, y, W(n + ".weight")), W(n + ".bias"));
    }
    ggml_tensor* attention(ggml_tensor* q_in, ggml_tensor* kv_in, const std::string& n) {
        const int64_t D = q_in->ne[0], Nq = q_in->ne[1], Nk = kv_in->ne[1], hd = D / kHeads;
        auto heads = [&](ggml_tensor* t, int64_t N) {
            return ggml_cont(ctx, ggml_permute(ctx, ggml_reshape_3d(ctx, t, hd, kHeads, N), 0, 2, 1, 3));
        };
        ggml_tensor* q = heads(linear(q_in, n + ".q_proj"), Nq);            // [hd, Nq, H]
        ggml_tensor* k = heads(linear(kv_in, n + ".k_proj"), Nk);
        ggml_tensor* v = heads(linear(kv_in, n + ".v_proj"), Nk);
        ggml_tensor* kq = ggml_mul_mat(ctx, k, q);                            // [Nk, Nq, H]
        ggml_prec_set_acc(kq, GGML_PREC_F32);
        kq = ggml_soft_max_ext(ctx, kq, nullptr, 1.0f / std::sqrt((float)hd), 0.0f);
        ggml_tensor* vt = ggml_cont(ctx, ggml_permute(ctx, v, 1, 0, 2, 3));  // [Nk, hd, H]
        ggml_tensor* o = ggml_mul_mat(ctx, vt, kq);                           // [hd, Nq, H]
        ggml_prec_set_acc(o, GGML_PREC_F32);
        o = ggml_cont(ctx, ggml_permute(ctx, o, 0, 2, 1, 3));                 // [hd, H, Nq]
        return linear(ggml_reshape_2d(ctx, o, D, Nq), n + ".out_proj");
    }
    ggml_tensor* ff(ggml_tensor* x, const std::string& n) {
        return linear(ggml_gelu_erf(ctx, linear(x, n + ".linear1")), n + ".linear2");
    }
    ggml_tensor* self_layer(ggml_tensor* x, const std::string& n) {
        ggml_tensor* h = layer_norm(x, n + ".norm1");
        x = ggml_add(ctx, x, ggml_mul(ctx, attention(h, h, n + ".self_attn"), W(n + ".gamma_1.scale")));
        x = ggml_add(ctx, x, ggml_mul(ctx, ff(layer_norm(x, n + ".norm2"), n), W(n + ".gamma_2.scale")));
        return norm_out(x, n + ".norm_out");
    }
    ggml_tensor* cross_layer(ggml_tensor* q, ggml_tensor* k, const std::string& n) {
        ggml_tensor* x = ggml_add(ctx, q, ggml_mul(ctx, attention(layer_norm(q, n + ".norm1"),
                                  layer_norm(k, n + ".norm2"), n + ".cross_attn"), W(n + ".gamma_1.scale")));
        x = ggml_add(ctx, x, ggml_mul(ctx, ff(layer_norm(x, n + ".norm3"), n), W(n + ".gamma_2.scale")));
        return norm_out(x, n + ".norm_out");
    }
};

// Positional embeddings, computed on the host exactly as demucs.transformer does.
std::vector<float> sin_embedding_1d(int T, int D, double max_period) {
    std::vector<float> e((size_t)T * D);
    const int half = D / 2;
    for (int t = 0; t < T; t++)
        for (int i = 0; i < half; i++) {
            const float phase = (float)t / std::pow((float)max_period, (float)i / (float)(half - 1));
            e[(size_t)t * D + i] = std::cos(phase);
            e[(size_t)t * D + half + i] = std::sin(phase);
        }
    return e;   // [D, T] in ggml ne
}

std::vector<float> sin_embedding_2d(int D, int Fr, int T1, double max_period) {
    // torch: pe [D, Fr, T1]; then "b c fr t1 -> b (t1 fr) c" -> ggml ne [D, Fr*T1].
    std::vector<float> e((size_t)D * Fr * T1);
    const int dm = D / 2;
    for (int i = 0; i < dm / 2; i++) {
        const float div = std::exp((float)(2 * i) * -(std::log((float)max_period) / (float)dm));
        for (int t = 0; t < T1; t++)
            for (int f = 0; f < Fr; f++) {
                float* v = &e[((size_t)t * Fr + f) * D];
                v[2 * i] = std::sin((float)t * div);
                v[2 * i + 1] = std::cos((float)t * div);
                v[dm + 2 * i] = std::sin((float)f * div);
                v[dm + 2 * i + 1] = std::cos((float)f * div);
            }
    }
    return e;
}

double mean_of(const float* x, size_t n) {
    double s = 0;
    for (size_t i = 0; i < n; i++) s += x[i];
    return s / n;
}
double std_of(const float* x, size_t n, double mean) {   // unbiased, like torch.std
    double s = 0;
    for (size_t i = 0; i < n; i++) { const double d = x[i] - mean; s += d * d; }
    return std::sqrt(s / (n - 1));
}

int resolve_dsp_threads(int requested) {
    const int clamped = std::clamp(requested, 1, 4);
    const unsigned hw = std::thread::hardware_concurrency();
    if (hw == 0) return clamped;
    return std::min(clamped, static_cast<int>(hw));
}

int validate_segment(int sample_rate, int segment_samples) {
    if (sample_rate != 44100 || segment_samples != 262144) {
        throw std::runtime_error("Unsupported Demucs sample rate or segment length");
    }
    return segment_samples;
}

template <typename Fn>
void run_parallel(int count, int max_workers, Fn&& fn) {
    const int n_workers = std::min(count, std::max(1, max_workers));
    if (n_workers <= 1) {
        for (int i = 0; i < count; ++i) fn(0, i);
        return;
    }
    std::vector<std::thread> workers;
    workers.reserve(static_cast<size_t>(n_workers - 1));
    std::vector<std::exception_ptr> errors(static_cast<size_t>(n_workers));
    for (int w = 1; w < n_workers; ++w) {
        try {
            workers.emplace_back([w, n_workers, count, &fn, &errors]() {
                try {
                    for (int i = w; i < count; i += n_workers) fn(w, i);
                } catch (...) {
                    errors[w] = std::current_exception();
                }
            });
        } catch (...) {
            for (auto& t : workers) {
                if (t.joinable()) t.join();
            }
            throw;
        }
    }
    try {
        for (int i = 0; i < count; i += n_workers) fn(0, i);
    } catch (...) {
        errors[0] = std::current_exception();
    }
    for (auto& t : workers) {
        if (t.joinable()) t.join();
    }
    for (auto& err : errors) {
        if (err) std::rethrow_exception(err);
    }
}

} // namespace

// ---------------------------------------------------------------------------------------------

struct HTDemucs::Impl {
    const ggml_backend_t backend;
    const GgufModel model;
    const int sample_rate;
    const int stems;
    const int segment_samples;
    const int dsp_threads;
    static constexpr int channels = 2;
    DemucsStftPlan stft_plan;
    std::unique_ptr<Graph> graph;

    mutable std::vector<float> mag;
    mutable std::vector<float> wav;
    mutable std::vector<float> ox;
    mutable std::vector<float> oxt;
    mutable std::vector<DemucsStftScratch> worker_scratches;

    Impl(const std::string& path, ggml_backend_t backend, int segment_samples, int num_threads)
        : backend(backend), model(path, backend), sample_rate(model.u32("stems.samplerate")),
          stems(model.stem_count()), segment_samples(segment_samples),
          dsp_threads(resolve_dsp_threads(num_threads)),
          stft_plan(kNfft, validate_segment(sample_rate, segment_samples)) {
        const int T = n_frames(), F = kNfft / 2;
        mag.resize(static_cast<size_t>(2) * channels * F * T);
        wav.resize(static_cast<size_t>(channels) * segment_samples);
        ox.resize(static_cast<size_t>(stems) * 2 * channels * F * T);
        oxt.resize(static_cast<size_t>(stems) * channels * segment_samples);
        worker_scratches.resize(static_cast<size_t>(dsp_threads));
        for (auto& s : worker_scratches) stft_plan.init_scratch(s);
        graph = build();
    }

    // Frame/length bookkeeping of one segment, identical to the torch forward.
    int n_frames() const { return (segment_samples + kHop - 1) / kHop; }

    std::unique_ptr<Graph> build() const {
        auto g = std::make_unique<Graph>();
        const size_t n_nodes = 8192;
        ggml_init_params ip = {ggml_tensor_overhead() * n_nodes * 2 + ggml_graph_overhead_custom(n_nodes, false),
                               nullptr, true};
        g->ctx = ggml_init(ip);
        ggml_context* ctx = g->ctx;
        if (!ctx) throw std::runtime_error("Failed to allocate the Demucs graph context");
        Builder b{ctx, model, "m0."};
        const int S = stems, C = channels;
        const int T = n_frames(), F = kNfft / 2, L = segment_samples;

        g->in_x = ggml_new_tensor_3d(ctx, GGML_TYPE_F32, T, F, 2 * C);
        g->in_xt = ggml_new_tensor_3d(ctx, GGML_TYPE_F32, L, 1, C);
        ggml_set_input(g->in_x);
        ggml_set_input(g->in_xt);

        ggml_tensor* x = g->in_x;
        ggml_tensor* xt = g->in_xt;
        std::vector<ggml_tensor*> saved, saved_t;
        std::vector<int64_t> lengths_t;
        for (int i = 0; i < kDepth; i++) {
            const std::string e = std::to_string(i);
            lengths_t.push_back(xt->ne[0]);
            xt = b.encoder("tencoder." + e, xt, false);
            saved_t.push_back(xt);
            x = b.encoder("encoder." + e, x, true);
            if (i == 0) x = ggml_add(ctx, x, b.W("freq_emb"));
            saved.push_back(x);
        }

        // Cross-transformer at the bottom.
        const int64_t Fb = x->ne[1], Tb = x->ne[0], Cb = x->ne[2], Lb = xt->ne[0];
        ggml_tensor* tok = ggml_cont(ctx, ggml_permute(ctx, x, 2, 1, 0, 3));          // [C, F, T]
        // htdemucs/_ft widen 384 -> 512 around the transformer (bottom_channels); _6s does not.
        const bool bottom = model.has(b.pfx + "channel_upsampler.weight");
        tok = ggml_reshape_2d(ctx, tok, Cb, Fb * Tb);
        ggml_tensor* tokt = ggml_cont(ctx, ggml_transpose(ctx, ggml_reshape_2d(ctx, xt, Lb, Cb)));
        if (bottom) {
            tok = b.linear(tok, "channel_upsampler");
            tokt = b.linear(tokt, "channel_upsampler_t");
        }
        const int64_t D = tok->ne[0];
        g->pos2d = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, D, Fb * Tb);
        g->pos1d = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, D, Lb);
        ggml_set_input(g->pos2d);
        ggml_set_input(g->pos1d);
        tok = ggml_add(ctx, b.layer_norm(tok, "crosstransformer.norm_in"), g->pos2d);
        tokt = ggml_add(ctx, b.layer_norm(tokt, "crosstransformer.norm_in_t"), g->pos1d);
        for (int l = 0; l < kLayers; l++) {
            const std::string n = "crosstransformer.layers." + std::to_string(l);
            const std::string nt = "crosstransformer.layers_t." + std::to_string(l);
            if (l % 2 == 0) {
                tok = b.self_layer(tok, n);
                tokt = b.self_layer(tokt, nt);
            } else {
                ggml_tensor* old = tok;
                tok = b.cross_layer(tok, tokt, n);
                tokt = b.cross_layer(tokt, old, nt);
            }
        }
        if (bottom) tok = b.linear(tok, "channel_downsampler");
        x = ggml_cont(ctx, ggml_permute(ctx, ggml_reshape_3d(ctx, tok, Cb, Fb, Tb), 2, 1, 0, 3));  // [T, F, C]
        if (bottom) tokt = b.linear(tokt, "channel_downsampler_t");
        xt = ggml_reshape_3d(ctx, ggml_cont(ctx, ggml_transpose(ctx, tokt)), Lb, 1, Cb);

        for (int i = 0; i < kDepth; i++) {
            const std::string d = std::to_string(i);
            const bool last = i == kDepth - 1;
            x = b.decoder("decoder." + d, x, saved[kDepth - 1 - i], true, last, 0);
            xt = b.decoder("tdecoder." + d, xt, saved_t[kDepth - 1 - i], false, last,
                           lengths_t[kDepth - 1 - i]);
        }
        if (x->ne[0] != T || x->ne[1] != F || x->ne[2] != S * 2 * C ||
            xt->ne[0] != L || xt->ne[1] != 1 || xt->ne[2] != S * C)
            throw std::runtime_error("htdemucs: unexpected output shape");
        g->out_x = x;
        g->out_xt = xt;
        ggml_set_output(x);
        ggml_set_output(xt);

        g->gf = ggml_new_graph_custom(ctx, n_nodes, false);
        ggml_build_forward_expand(g->gf, x);
        ggml_build_forward_expand(g->gf, xt);

        g->alloc = ggml_gallocr_new(ggml_backend_get_default_buffer_type(backend));
        if (!g->alloc || !ggml_gallocr_alloc_graph(g->alloc, g->gf))
            throw std::runtime_error("htdemucs: failed to allocate the compute graph");

        // Vulkan checks allocated tensor buffer offsets for ops like MUL_MAT.
        for (int i = 0; i < ggml_graph_n_nodes(g->gf); ++i) {
            const auto* node = ggml_graph_node(g->gf, i);
            if (!ggml_backend_supports_op(backend, node)) {
                throw std::runtime_error(std::string("Unsupported Demucs backend operator: ") + ggml_op_name(node->op));
            }
        }

        g->pos2d_data = sin_embedding_2d((int)D, (int)Fb, (int)Tb, 10000.0);
        g->pos1d_data = sin_embedding_1d((int)Lb, (int)D, 10000.0);
        return g;
    }

    // Raw planar audio [C][L] -> [S][C][L], with the model's per-chunk normalisation.
    void run(Graph& g, const float* seg, float* out) const {
        const int S = stems, C = channels, L = segment_samples;
        const int T = n_frames(), F = kNfft / 2;
        const size_t plane_size = static_cast<size_t>(F) * static_cast<size_t>(T);

        // Spectrogram, complex-as-channels: channel index c*2 + {re, im}; layout [T, F, 2C].
        run_parallel(C, dsp_threads, [&](int worker, int c) {
            stft_plan.spec_into(
                seg + static_cast<size_t>(c) * L,
                &mag[static_cast<size_t>(2 * c) * plane_size],
                &mag[static_cast<size_t>(2 * c + 1) * plane_size],
                worker_scratches[static_cast<size_t>(worker)]
            );
        });
        const double mean = mean_of(mag.data(), mag.size());
        const double sd = std_of(mag.data(), mag.size(), mean);
        for (float& v : mag) v = (float)((v - mean) / (1e-5 + sd));

        std::memcpy(wav.data(), seg, wav.size() * sizeof(float));
        const double meant = mean_of(wav.data(), wav.size());
        const double sdt = std_of(wav.data(), wav.size(), meant);
        for (float& v : wav) v = (float)((v - meant) / (1e-5 + sdt));

        ggml_backend_tensor_set(g.in_x, mag.data(), 0, mag.size() * sizeof(float));
        ggml_backend_tensor_set(g.in_xt, wav.data(), 0, wav.size() * sizeof(float));
        ggml_backend_tensor_set(g.pos2d, g.pos2d_data.data(), 0, g.pos2d_data.size() * sizeof(float));
        ggml_backend_tensor_set(g.pos1d, g.pos1d_data.data(), 0, g.pos1d_data.size() * sizeof(float));
        const auto status = ggml_backend_graph_compute(backend, g.gf);
        if (status != GGML_STATUS_SUCCESS) {
            throw std::runtime_error(std::string("Demucs graph compute failed: ") + ggml_status_to_string(status));
        }

        ggml_backend_tensor_get(g.out_x, ox.data(), 0, ox.size() * sizeof(float));
        ggml_backend_tensor_get(g.out_xt, oxt.data(), 0, oxt.size() * sizeof(float));

        run_parallel(S * C, dsp_threads, [&](int worker, int job) {
            const int s = job / C;
            const int c = job % C;
            const float* re = &ox[static_cast<size_t>(s * 2 * C + 2 * c) * plane_size];
            const float* im = &ox[static_cast<size_t>(s * 2 * C + 2 * c + 1) * plane_size];
            const float* t = &oxt[(static_cast<size_t>(s) * C + c) * L];
            float* o = out + (static_cast<size_t>(s) * C + c) * L;
            stft_plan.ispec_into(
                re, im, sd, mean, t, sdt, meant, o,
                worker_scratches[static_cast<size_t>(worker)]
            );
        });
    }
};

HTDemucs::HTDemucs(const std::string& path, ggml_backend_t backend, int segment_samples, int num_threads)
    : p_(std::make_unique<Impl>(path, backend, segment_samples, num_threads)) {}

HTDemucs::~HTDemucs() = default;
int HTDemucs::stem_count() const { return p_->stems; }
int HTDemucs::sample_rate() const { return p_->sample_rate; }

void HTDemucs::process(const float* input, float* output) const {
    p_->run(*p_->graph, input, output);
}

} // namespace st
