#include "bs_roformer/inference.h"
#include "model.h"
#include "stft.h"
#include <complex>
#include <algorithm>
#include <cstdio>
#include <map>
#include <ggml.h>
#include <ggml-alloc.h>
#include <ggml-backend.h>
#include "gguf_backend.h"
#include <stdexcept>
#include <utility>

using Complex = std::complex<float>;

namespace {
constexpr int kGraphCapacity = 65536;

struct ChannelFreqEntry {
    int f;
    int raw_freq_idx;
};
}

struct Inference::CpuScratch {
    int hann_win_length = -1;
    std::vector<float> hann_window;

    int ws_n_frames = -1;
    int ws_n_fft = -1;
    int ws_hop_length = -1;
    int ws_win_length = -1;
    std::vector<float> istft_window_sum;

    bool channel_freq_ready = false;
    std::vector<std::vector<ChannelFreqEntry>> channel_freq_maps;

    std::vector<float> channel_audio;
    std::vector<std::vector<float>> stft_outputs;
    std::vector<float> model_input;
    std::vector<float> mask;
    std::vector<float> istft_in;
    std::vector<std::vector<float>> output_channels;

    void EnsureHannWindow(int win_length) {
        if (hann_win_length == win_length && hann_window.size() == static_cast<size_t>(win_length)) {
            return;
        }
        hann_window.resize(win_length);
        stft::hann_window(hann_window.data(), win_length);
        hann_win_length = win_length;
        ws_win_length = -1;
    }

    void EnsureIstftWindowSum(int n_frames, int n_fft, int hop_length, int win_length) {
        EnsureHannWindow(win_length);
        if (ws_n_frames == n_frames && ws_n_fft == n_fft &&
            ws_hop_length == hop_length && ws_win_length == win_length) {
            return;
        }
        stft::compute_istft_window_sum(
            n_frames, n_fft, hop_length, win_length, hann_window.data(), istft_window_sum);
        ws_n_frames = n_frames;
        ws_n_fft = n_fft;
        ws_hop_length = hop_length;
        ws_win_length = win_length;
    }

    void EnsureChannelFreqMaps(const std::vector<int>& freq_indices, int n_freq, int channels) {
        if (channel_freq_ready) return;
        std::vector<std::vector<ChannelFreqEntry>> maps(static_cast<size_t>(channels));
        for (size_t f = 0; f < freq_indices.size(); ++f) {
            const int freq_stereo_idx = freq_indices[f];
            if (freq_stereo_idx < 0) {
                throw std::runtime_error("Invalid negative freq_indices entry in BS-Roformer model");
            }
            const int ch = freq_stereo_idx % channels;
            const int raw_freq_idx = freq_stereo_idx / channels;
            if (raw_freq_idx >= n_freq) {
                throw std::runtime_error("Out-of-range freq_indices entry in BS-Roformer model");
            }
            maps[ch].push_back({static_cast<int>(f), raw_freq_idx});
        }
        channel_freq_maps = std::move(maps);
        channel_freq_ready = true;
    }
};

struct Inference::GraphState {
    int n_frames = 0;
    ggml_context* ctx = nullptr;
    ggml_cgraph* gf = nullptr;
    ggml_gallocr* allocr = nullptr;
    ggml_backend_sched_t sched = nullptr;
    ggml_backend_t cpu_fallback = nullptr;
    ggml_tensor* input_tensor = nullptr;
    ggml_tensor* pos_time = nullptr;
    ggml_tensor* pos_freq = nullptr;
    ggml_tensor* mask_out_tensor = nullptr;
    std::vector<int32_t> pos_time_data;
    std::vector<int32_t> pos_freq_data;

    ~GraphState() {
        if (sched) ggml_backend_sched_free(sched);
        if (allocr) ggml_gallocr_free(allocr);
        if (cpu_fallback) ggml_backend_free(cpu_fallback);
        if (ctx) ggml_free(ctx);
    }
};

Inference::Inference(const std::string& model_path, int backend_kind, int num_threads)
    : scratch_(std::make_unique<CpuScratch>()) {
    model_ = std::make_unique<BSRoformer>();
    model_->Initialize(model_path, backend_kind, num_threads);
}

const char* Inference::GetBackendName() const {
    return model_ ? model_->GetBackendName() : "none";
}

int Inference::GetSampleRate() const {
    return model_->GetSampleRate();
}

int Inference::GetNumStems() const {
    return model_->GetNumStems();
}

Inference::~Inference() = default;

Inference::GraphState& Inference::EnsureGraph(int n_frames) {
    if (graph_ && graph_->n_frames == n_frames) return *graph_;
    graph_.reset();

    auto graph = std::make_unique<GraphState>();
    graph->n_frames = n_frames;

    // Tensor metadata is allocated here. The backend owns the actual compute buffers.
    const size_t metadataSize = 2 * kGraphCapacity * ggml_tensor_overhead()
        + ggml_graph_overhead_custom(kGraphCapacity, false);
    graph->ctx = ggml_init({metadataSize, nullptr, true});
    if (!graph->ctx) throw std::runtime_error("Failed to allocate BS-Roformer graph metadata");

    graph->gf = ggml_new_graph_custom(graph->ctx, kGraphCapacity, false);

    int batch = 1;
    int total_dim_input = model_->GetTotalDimInput();
    
    graph->input_tensor = ggml_new_tensor_3d(graph->ctx, GGML_TYPE_F32, total_dim_input, n_frames, batch);
    ggml_set_name(graph->input_tensor, "in.model");
    ggml_set_input(graph->input_tensor);

    // BandSplit -> Transformers -> MaskEstimator
    ggml_tensor* band_out = model_->BuildBandSplitGraph(graph->ctx, graph->input_tensor, graph->gf, n_frames, batch);
    if (!band_out) throw std::runtime_error("Failed to build BS-Roformer band-split graph");
    
    int n_bands = model_->GetNumBands();
    graph->pos_time = ggml_new_tensor_1d(graph->ctx, GGML_TYPE_I32, n_frames * n_bands);
    graph->pos_freq = ggml_new_tensor_1d(graph->ctx, GGML_TYPE_I32, n_bands * n_frames);
    ggml_set_name(graph->pos_time, "pos.time");
    ggml_set_name(graph->pos_freq, "pos.freq");
    ggml_set_input(graph->pos_time);
    ggml_set_input(graph->pos_freq);

    ggml_tensor* trans_out = model_->BuildTransformersGraph(graph->ctx, band_out, graph->gf, graph->pos_time, graph->pos_freq, n_frames, batch);
    if (!trans_out) throw std::runtime_error("Failed to build BS-Roformer transformer graph");
    graph->mask_out_tensor = model_->BuildMaskEstimatorGraph(graph->ctx, trans_out, graph->gf, n_frames, batch);
    if (!graph->mask_out_tensor) throw std::runtime_error("Failed to build BS-Roformer mask graph");
    ggml_backend_t backend = model_->GetBackend();
    if (model_->GetBackendKind() == kGgufBackendHexagon) {
        const int n_nodes = ggml_graph_n_nodes(graph->gf);
        int supported_count = 0;
        std::map<std::string, int> unsupported_ops;
        std::vector<std::string> unsupported_samples;
        for (int i = 0; i < n_nodes; ++i) {
            const ggml_tensor* node = ggml_graph_node(graph->gf, i);
            if (ggml_backend_supports_op(backend, node)) {
                ++supported_count;
            } else {
                const char* op_name = ggml_op_name(node->op);
                ++unsupported_ops[op_name ? op_name : "unknown"];
                if (unsupported_samples.size() < 20) {
                    char buf[256];
                    std::snprintf(buf, sizeof(buf), "%s(%s ne=[%lld,%lld,%lld,%lld] type=%s)",
                                  op_name ? op_name : "?",
                                  node->name,
                                  (long long)node->ne[0], (long long)node->ne[1],
                                  (long long)node->ne[2], (long long)node->ne[3],
                                  ggml_type_name(node->type));
                    unsupported_samples.emplace_back(buf);
                }
            }
        }
        std::fprintf(stderr, "[Hexagon] Graph offload: %d/%d nodes supported (%.2f%%)\n",
                     supported_count, n_nodes,
                     n_nodes > 0 ? 100.0 * supported_count / n_nodes : 0.0);
        if (!unsupported_ops.empty()) {
            std::fprintf(stderr, "[Hexagon] Unsupported ops by type:");
            for (const auto& kv : unsupported_ops) {
                std::fprintf(stderr, " %s=%d", kv.first.c_str(), kv.second);
            }
            std::fprintf(stderr, "\n");
            for (const auto& sample : unsupported_samples) {
                std::fprintf(stderr, "[Hexagon]   sample: %s\n", sample.c_str());
            }
            graph->cpu_fallback = OpenGgufBackend(kGgufBackendCpu, model_->GetNumThreads());
            ggml_backend_t backends[2] = {backend, graph->cpu_fallback};
            ggml_backend_buffer_type_t bufts[2] = {
                ggml_backend_get_default_buffer_type(backend),
                ggml_backend_get_default_buffer_type(graph->cpu_fallback),
            };
            graph->sched = ggml_backend_sched_new(backends, bufts, 2, kGraphCapacity, false, true);
            if (!graph->sched || !ggml_backend_sched_alloc_graph(graph->sched, graph->gf)) {
                throw std::runtime_error("Failed to allocate BS-Roformer Hexagon+CPU scheduled graph");
            }
            std::fprintf(stderr, "[Hexagon] Using ggml_backend_sched (splits=%d)\n",
                         ggml_backend_sched_get_n_splits(graph->sched));
        } else {
            graph->allocr = ggml_gallocr_new(ggml_backend_get_default_buffer_type(backend));
            if (!graph->allocr || !ggml_gallocr_alloc_graph(graph->allocr, graph->gf)) {
                throw std::runtime_error("Failed to allocate BS-Roformer Hexagon compute buffers");
            }
        }
    } else {
        graph->allocr = ggml_gallocr_new(ggml_backend_get_default_buffer_type(backend));
        if (!graph->allocr || !ggml_gallocr_alloc_graph(graph->allocr, graph->gf)) {
            throw std::runtime_error("Failed to allocate BS-Roformer compute buffers");
        }

        // The Vulkan backend checks the Flash Attention tensors' allocated buffer offsets.
        for (int i = 0; i < ggml_graph_n_nodes(graph->gf); ++i) {
            const ggml_tensor* node = ggml_graph_node(graph->gf, i);
            if (!ggml_backend_supports_op(backend, node)) {
                throw std::runtime_error(std::string("Unsupported BS-Roformer backend operator: ") + ggml_op_name(node->op));
            }
        }
    }

    const int positionCount = n_frames * n_bands;
    graph->pos_time_data.resize(positionCount);
    graph->pos_freq_data.resize(positionCount);
    for (int i = 0; i < positionCount; ++i) {
        graph->pos_time_data[i] = i % n_frames;
        graph->pos_freq_data[i] = i % n_bands;
    }

    graph_ = std::move(graph);
    return *graph_;
}

void Inference::ComputeSTFT(const float* input_audio,
                            size_t in_len,
                            std::vector<std::vector<float>>& stft_outputs,
                            int& n_frames,
                            CpuScratch& scratch) {
    int n_fft = model_->GetNFFT();
    int hop_length = model_->GetHopLength();
    int win_length = model_->GetWinLength();
    int n_freq = n_fft / 2 + 1;
    int channels = 2; 

    scratch.EnsureHannWindow(win_length);

    stft_outputs.resize(channels);
    int n_samples = static_cast<int>(in_len / static_cast<size_t>(channels));

    for (int ch = 0; ch < channels; ++ch) {
        scratch.channel_audio.resize(n_samples);
        for (int i = 0; i < n_samples; ++i) {
            scratch.channel_audio[i] = input_audio[ch + i * channels];
        }

        stft_outputs[ch].resize(static_cast<size_t>(n_freq) * static_cast<size_t>(n_samples / hop_length + 5) * 2);
        stft::compute_stft(scratch.channel_audio.data(), n_samples, n_fft, hop_length, win_length,
                           scratch.hann_window.data(), true, stft_outputs[ch].data(), &n_frames);
    }
}

void Inference::PrepareModelInput(const std::vector<std::vector<float>>& stft_outputs,
                                  int n_frames,
                                  std::vector<float>& model_input_rearranged) {
    const std::vector<int>& freq_indices = model_->GetFreqIndices();
    int num_freq_indices = static_cast<int>(freq_indices.size());
    int total_dim_input = model_->GetTotalDimInput();
    int channels = 2;
    if (num_freq_indices * 2 > total_dim_input) {
        throw std::runtime_error("Invalid BS-Roformer freq_indices vs total_dim_input");
    }

    model_input_rearranged.resize(static_cast<size_t>(n_frames) * static_cast<size_t>(total_dim_input));

    for (int t = 0; t < n_frames; ++t) {
        for (int f = 0; f < num_freq_indices; ++f) {
            int idx = freq_indices[f];
            int raw_freq_idx = idx / channels;
            int ch = idx % channels;

            int in_idx_ch = (raw_freq_idx * n_frames + t) * 2;
            int out_idx = t * total_dim_input + f * 2;

            model_input_rearranged[out_idx + 0] = stft_outputs[ch][in_idx_ch + 0];
            model_input_rearranged[out_idx + 1] = stft_outputs[ch][in_idx_ch + 1];
        }
    }
}

void Inference::PostProcessAndISTFT(const std::vector<float>& mask_output,
                                    const std::vector<std::vector<float>>& stft_outputs,
                                    int n_frames,
                                    size_t stem_stride,
                                    float* out_stems,
                                    CpuScratch& scratch) {
    int n_fft = model_->GetNFFT();
    int hop_length = model_->GetHopLength();
    int win_length = model_->GetWinLength();
    int n_freq = n_fft / 2 + 1;
    int channels = 2;

    const std::vector<int>& freq_indices = model_->GetFreqIndices();
    int num_freq_indices = static_cast<int>(freq_indices.size());
    int mask_features = num_freq_indices * 2;
    int num_stems = model_->GetNumStems();
    // Tensor layout: [mask_features, num_stems, n_frames, batch]
    // GGML stride for time t is: mask_features * num_stems
    int stride_time = mask_features * num_stems;
    if (mask_output.size() < static_cast<size_t>(stride_time) * static_cast<size_t>(n_frames)) {
        throw std::runtime_error("BS-Roformer mask output buffer smaller than expected");
    }

    scratch.EnsureIstftWindowSum(n_frames, n_fft, hop_length, win_length);
    scratch.EnsureChannelFreqMaps(freq_indices, n_freq, channels);
    scratch.output_channels.resize(channels);
    
    const std::vector<int>& num_bands_per_freq = model_->GetNumBandsPerFreq();
    if (static_cast<int>(num_bands_per_freq.size()) < n_freq) {
        throw std::runtime_error("Invalid num_bands_per_freq size in BS-Roformer model");
    }
    const size_t istft_input_size = static_cast<size_t>(n_freq) * static_cast<size_t>(n_frames) * 2;
    const int approx_len = (n_frames - 1) * hop_length + n_fft;
    const float* cached_window_sum = scratch.istft_window_sum.empty() ? nullptr : scratch.istft_window_sum.data();
    const size_t in_samples = stem_stride / static_cast<size_t>(channels);

    // Process each stem
    for (int stem = 0; stem < num_stems; ++stem) {
        int n_samples_out = 0;
        const size_t stem_offset = static_cast<size_t>(stem) * static_cast<size_t>(mask_features);

        for (int ch = 0; ch < channels; ++ch) {
            scratch.istft_in.resize(istft_input_size);
            std::fill(scratch.istft_in.begin(), scratch.istft_in.end(), 0.0f);

            // Rejected: directly combining mask scatter, normalization, and complex
            // multiply changed output numerics and triggered a test_inference stack
            // protection failure. Keep the original two-pass math order.
            const auto& ch_entries = scratch.channel_freq_maps[ch];
            for (int t = 0; t < n_frames; ++t) {
                const float* mask_row = mask_output.data() + static_cast<size_t>(t) * static_cast<size_t>(stride_time) + stem_offset;
                const size_t t_offset = static_cast<size_t>(t) * 2;
                for (const auto& entry : ch_entries) {
                    const size_t mask_idx = static_cast<size_t>(entry.f) * 2;
                    const size_t dst_idx = static_cast<size_t>(entry.raw_freq_idx) * static_cast<size_t>(n_frames) * 2 + t_offset;
                    scratch.istft_in[dst_idx + 0] += mask_row[mask_idx + 0];
                    scratch.istft_in[dst_idx + 1] += mask_row[mask_idx + 1];
                }
            }

            for (int f = 0; f < n_freq; ++f) {
                float denom = (float)num_bands_per_freq[f];
                if (denom < 1e-8f) denom = 1e-8f;

                for (int t = 0; t < n_frames; ++t) {
                    int dst_idx = (f * n_frames + t) * 2;
                    int stft_idx = dst_idx;
                    Complex stft_val(stft_outputs[ch][stft_idx + 0], stft_outputs[ch][stft_idx + 1]);
                    Complex mask_val(scratch.istft_in[dst_idx + 0], scratch.istft_in[dst_idx + 1]);
                    mask_val /= denom;
                    Complex masked = stft_val * mask_val;
                    scratch.istft_in[dst_idx + 0] = masked.real();
                    scratch.istft_in[dst_idx + 1] = masked.imag();
                }
            }
            
            // Zero DC if enabled
            if (model_->GetZeroDC()) {
                for (int t = 0; t < n_frames; ++t) {
                    // f=0 is DC component
                    int dst_idx = (0 * n_frames + t) * 2; 
                    scratch.istft_in[dst_idx + 0] = 0.0f;
                    scratch.istft_in[dst_idx + 1] = 0.0f;
                }
            }
            
            scratch.output_channels[ch].resize(static_cast<size_t>(approx_len + n_fft));
            stft::compute_istft(scratch.istft_in.data(), n_freq, n_frames, n_fft, hop_length, win_length,
                                scratch.hann_window.data(), true, approx_len, scratch.output_channels[ch].data(),
                                cached_window_sum);
            if (ch == 0) n_samples_out = approx_len;
            scratch.output_channels[ch].resize(static_cast<size_t>(n_samples_out));
        }

        const size_t copy_samples = std::min(static_cast<size_t>(n_samples_out), in_samples);
        float* stem_out = out_stems + static_cast<size_t>(stem) * stem_stride;
        for (size_t i = 0; i < copy_samples; ++i) {
            for (int ch = 0; ch < channels; ++ch) {
                stem_out[ch + i * channels] = scratch.output_channels[ch][i];
            }
        }
        const size_t written_floats = copy_samples * static_cast<size_t>(channels);
        if (written_floats < stem_stride) {
            std::fill(stem_out + written_floats, stem_out + stem_stride, 0.0f);
        }
    }
}

size_t Inference::ProcessChunkInto(const float* chunk_audio,
                                   size_t in_len,
                                   float* out_stems,
                                   size_t out_capacity) {
    if (in_len == 0) return 0;
    if (chunk_audio == nullptr || out_stems == nullptr || (in_len % 2) != 0) {
        throw std::invalid_argument("Invalid BS-Roformer chunk buffer or odd interleaved length");
    }

    const int num_stems = model_->GetNumStems();
    if (num_stems <= 0 || in_len > out_capacity / static_cast<size_t>(num_stems)) {
        throw std::runtime_error("Output buffer too small for separated stems");
    }

    CpuScratch& scratch = *scratch_;
    const int n_freq = model_->GetNFFT() / 2 + 1;
    scratch.EnsureChannelFreqMaps(model_->GetFreqIndices(), n_freq, 2);

    int n_frames = 0;
    ComputeSTFT(chunk_audio, in_len, scratch.stft_outputs, n_frames, scratch);
    if (n_frames <= 0) {
        throw std::runtime_error("BS-Roformer STFT produced zero frames");
    }
    PrepareModelInput(scratch.stft_outputs, n_frames, scratch.model_input);

    auto& graph = EnsureGraph(n_frames);
    ggml_backend_tensor_set(graph.input_tensor, scratch.model_input.data(), 0, ggml_nbytes(graph.input_tensor));
    ggml_backend_tensor_set(graph.pos_time, graph.pos_time_data.data(), 0, ggml_nbytes(graph.pos_time));
    ggml_backend_tensor_set(graph.pos_freq, graph.pos_freq_data.data(), 0, ggml_nbytes(graph.pos_freq));

    const auto status = graph.sched
        ? ggml_backend_sched_graph_compute(graph.sched, graph.gf)
        : ggml_backend_graph_compute(model_->GetBackend(), graph.gf);
    if (status != GGML_STATUS_SUCCESS) {
        throw std::runtime_error(std::string("GGML graph compute failed: ") + ggml_status_to_string(status));
    }

    scratch.mask.resize(static_cast<size_t>(ggml_nelements(graph.mask_out_tensor)));
    ggml_backend_tensor_get(graph.mask_out_tensor, scratch.mask.data(), 0, ggml_nbytes(graph.mask_out_tensor));
    PostProcessAndISTFT(scratch.mask, scratch.stft_outputs, n_frames, in_len, out_stems, scratch);
    return static_cast<size_t>(num_stems) * in_len;
}
