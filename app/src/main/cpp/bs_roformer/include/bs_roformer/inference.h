#pragma once

#include <cstddef>
#include <memory>
#include <string>
#include <vector>

class BSRoformer;

class Inference {
public:
    Inference(const std::string& model_path, int backend_kind, int num_threads);
    ~Inference();

    const char* GetBackendName() const;
    int GetSampleRate() const;
    int GetNumStems() const;

    // One interleaved stereo chunk in, one interleaved stereo vector per stem out.
    std::vector<std::vector<float>> ProcessChunk(const std::vector<float>& chunk_audio);

    // One interleaved stereo chunk in, concatenated interleaved stereo stems written into out_stems.
    // Single-threaded per Inference instance (reuses internal scratch buffers).
    size_t ProcessChunkInto(const float* chunk_audio, size_t in_len, float* out_stems, size_t out_capacity);

private:
    struct CpuScratch;
    struct GraphState;

    std::unique_ptr<BSRoformer> model_;
    std::unique_ptr<GraphState> graph_;
    std::unique_ptr<CpuScratch> scratch_;

    GraphState& EnsureGraph(int n_frames);
    void ComputeSTFT(const float* input_audio, size_t in_len,
                     std::vector<std::vector<float>>& stft_outputs,
                     int& n_frames, CpuScratch& scratch);
    void PrepareModelInput(const std::vector<std::vector<float>>& stft_outputs,
                           int n_frames, std::vector<float>& model_input_rearranged);
    void PostProcessAndISTFT(const std::vector<float>& mask_output,
                             const std::vector<std::vector<float>>& stft_outputs,
                             int n_frames, size_t stem_stride, float* out_stems,
                             CpuScratch& scratch);
};
