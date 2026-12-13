#include "bs_roformer/inference.h"
#include "model.h"
#include "stft.h"
#include <complex>
#include <algorithm>
#include <ggml.h>
#include <ggml-alloc.h>
#include <ggml-backend.h>
#include <stdexcept>
#include <utility>

using Complex = std::complex<float>;

namespace {
constexpr int kGraphCapacity = 65536;
}

struct Inference::CpuScratch {
    int hann_win_length = -1;
    std::vector<float> hann_window;
    std::vector<float> channel_audio;
    std::vector<float> istft_in;
    std::vector<std::vector<float>> output_channels;

    void EnsureHannWindow(int win_length) {
        if (hann_win_length == win_length && hann_window.size() == static_cast<size_t>(win_length)) {
            return;
        }
        hann_window.resize(win_length);
        stft::hann_window(hann_window.data(), win_length);
        hann_win_length = win_length;
    }
};

struct Inference::GraphState {
    int n_frames = 0;
    ggml_context* ctx = nullptr;
    ggml_cgraph* gf = nullptr;
    ggml_gallocr* allocr = nullptr;
    ggml_tensor* input_tensor = nullptr;
    ggml_tensor* pos_time = nullptr;
    ggml_tensor* pos_freq = nullptr;
    ggml_tensor* mask_out_tensor = nullptr;
    std::vector<int32_t> pos_time_data;
    std::vector<int32_t> pos_freq_data;

    ~GraphState() {
        if (allocr) ggml_gallocr_free(allocr);
        if (ctx) ggml_free(ctx);
    }
};

Inference::Inference(const std::string& model_path, bool use_gpu, int num_threads)
    : scratch_(std::make_unique<CpuScratch>()) {
    model_ = std::make_unique<BSRoformer>();
    model_->Initialize(model_path, use_gpu, num_threads);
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

void Inference::ComputeSTFT(const std::vector<float>& input_audio,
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
    int n_samples = input_audio.size() / channels;

    for (int ch = 0; ch < channels; ++ch) {
        scratch.channel_audio.resize(n_samples);
        for (int i = 0; i < n_samples; ++i) {
            scratch.channel_audio[i] = input_audio[ch + i * channels];
        }

        stft_outputs[ch].resize(n_freq * (n_samples / hop_length + 5) * 2);
        stft::compute_stft(scratch.channel_audio.data(), n_samples, n_fft, hop_length, win_length,
                           scratch.hann_window.data(), true, stft_outputs[ch].data(), &n_frames);
    }
}

void Inference::PrepareModelInput(const std::vector<std::vector<float>>& stft_outputs,
                                  int n_frames,
                                  std::vector<float>& model_input_rearranged) {
    const std::vector<int>& freq_indices = model_->GetFreqIndices();
    int num_freq_indices = freq_indices.size();
    int total_dim_input = model_->GetTotalDimInput();
    int channels = 2;

    model_input_rearranged.resize(n_frames * total_dim_input);

    #ifdef USE_OPENMP
    #pragma omp parallel for
    #endif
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
                                    std::vector<std::vector<float>>& output_audio,
                                    CpuScratch& scratch) {
    int n_fft = model_->GetNFFT();
    int hop_length = model_->GetHopLength();
    int win_length = model_->GetWinLength();
    int n_freq = n_fft / 2 + 1;
    int channels = 2;

    const std::vector<int>& freq_indices = model_->GetFreqIndices();
    int num_freq_indices = freq_indices.size();
    int mask_features = num_freq_indices * 2;
    int num_stems = model_->GetNumStems();
    // Tensor layout: [mask_features, num_stems, n_frames, batch]
    // GGML stride for time t is: mask_features * num_stems
    int stride_time = mask_features * num_stems;
    
    output_audio.resize(num_stems);

    scratch.EnsureHannWindow(win_length);
    scratch.output_channels.resize(channels);
    
    const std::vector<int>& num_bands_per_freq = model_->GetNumBandsPerFreq();
    const int istft_input_size = n_freq * n_frames * 2;
    const int approx_len = (n_frames - 1) * hop_length + n_fft;

    // Process each stem
    for (int stem = 0; stem < num_stems; ++stem) {
        int n_samples_out = 0;

        for (int ch = 0; ch < channels; ++ch) {
            scratch.istft_in.resize(istft_input_size);
            std::fill(scratch.istft_in.begin(), scratch.istft_in.end(), 0.0f);

            // Rejected: directly combining mask scatter, normalization, and complex
            // multiply changed output numerics and triggered a test_inference stack
            // protection failure. Keep the original two-pass math order.
            for (int f = 0; f < num_freq_indices; ++f) {
                int freq_stereo_idx = freq_indices[f];
                if (freq_stereo_idx % channels != ch) {
                    continue;
                }
                int raw_freq_idx = freq_stereo_idx / channels;
                int dst_base = raw_freq_idx * n_frames * 2;

                for (int t = 0; t < n_frames; ++t) {
                    int mask_idx = t * stride_time + stem * mask_features + f * 2;
                    int dst_idx = dst_base + t * 2;
                    scratch.istft_in[dst_idx + 0] += mask_output[mask_idx + 0];
                    scratch.istft_in[dst_idx + 1] += mask_output[mask_idx + 1];
                }
            }

            #ifdef USE_OPENMP
            #pragma omp parallel for
            #endif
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
            
            scratch.output_channels[ch].resize(approx_len + n_fft);
            stft::compute_istft(scratch.istft_in.data(), n_freq, n_frames, n_fft, hop_length, win_length,
                                scratch.hann_window.data(), true, approx_len, scratch.output_channels[ch].data());
            if (ch == 0) n_samples_out = approx_len;
            scratch.output_channels[ch].resize(n_samples_out);
        }

        output_audio[stem].resize(channels * n_samples_out);
        for (int i = 0; i < n_samples_out; ++i) {
            for (int ch = 0; ch < channels; ++ch) {
                output_audio[stem][ch + i * channels] = scratch.output_channels[ch][i];
            }
        }
    }
}

std::vector<std::vector<float>> Inference::ProcessChunk(const std::vector<float>& chunk_audio) {
    if (chunk_audio.empty()) return {};

    CpuScratch& scratch = *scratch_;
    std::vector<std::vector<float>> stft_outputs;
    int n_frames = 0;
    ComputeSTFT(chunk_audio, stft_outputs, n_frames, scratch);
    std::vector<float> model_input;
    PrepareModelInput(stft_outputs, n_frames, model_input);

    auto& graph = EnsureGraph(n_frames);
    ggml_backend_tensor_set(graph.input_tensor, model_input.data(), 0, ggml_nbytes(graph.input_tensor));
    ggml_backend_tensor_set(graph.pos_time, graph.pos_time_data.data(), 0, ggml_nbytes(graph.pos_time));
    ggml_backend_tensor_set(graph.pos_freq, graph.pos_freq_data.data(), 0, ggml_nbytes(graph.pos_freq));

    const auto status = ggml_backend_graph_compute(model_->GetBackend(), graph.gf);
    if (status != GGML_STATUS_SUCCESS) {
        throw std::runtime_error(std::string("GGML graph compute failed: ") + ggml_status_to_string(status));
    }

    std::vector<float> mask(ggml_nelements(graph.mask_out_tensor));
    ggml_backend_tensor_get(graph.mask_out_tensor, mask.data(), 0, ggml_nbytes(graph.mask_out_tensor));
    std::vector<std::vector<float>> output;
    PostProcessAndISTFT(mask, stft_outputs, n_frames, output, scratch);
    for (auto& stem : output) stem.resize(chunk_audio.size());
    return output;
}
