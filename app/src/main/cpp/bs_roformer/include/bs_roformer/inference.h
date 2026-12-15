#pragma once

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

private:
    struct CpuScratch;
    struct GraphState;

    std::unique_ptr<BSRoformer> model_;
    std::unique_ptr<GraphState> graph_;
    std::unique_ptr<CpuScratch> scratch_;

    GraphState& EnsureGraph(int n_frames);
    void ComputeSTFT(const std::vector<float>& input_audio,
                     std::vector<std::vector<float>>& stft_outputs,
                     int& n_frames, CpuScratch& scratch);
    void PrepareModelInput(const std::vector<std::vector<float>>& stft_outputs,
                           int n_frames, std::vector<float>& model_input_rearranged);
    void PostProcessAndISTFT(const std::vector<float>& mask_output,
                             const std::vector<std::vector<float>>& stft_outputs,
                             int n_frames, std::vector<std::vector<float>>& output_audio,
                             CpuScratch& scratch);
};
