#pragma once

#include <ggml-backend.h>
#include <memory>
#include <string>

namespace st {

// Fixed-shape HTDemucs graph. The caller keeps the backend alive for this engine's lifetime.
class HTDemucs {
public:
    HTDemucs(const std::string& path, ggml_backend_t backend, int segment_samples, int num_threads = 4);
    ~HTDemucs();

    int stem_count() const;
    int sample_rate() const;

    // Input [channel][frame], output [stem][channel][frame].
    // Not thread-safe: concurrent calls on the same instance are not allowed (reuses internal buffers).
    void process(const float* input, float* output);

private:
    struct Impl;
    std::unique_ptr<Impl> p_;
};

} // namespace st
