// GGUF loading adapted from stems.cpp (MIT).
// See the root THIRD_PARTY_NOTICES.md for attribution.
#pragma once

#include <ggml.h>
#include <ggml-backend.h>
#include <gguf.h>

#include <cstdio>
#include <limits>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace st {

class GgufModel {
public:
    GgufModel(const std::string& path, ggml_backend_t backend) {
        ggml_context* context = nullptr;
        metadata_.reset(gguf_init_from_file(path.c_str(), { true, &context }));
        context_.reset(context);
        if (!metadata_ || !context_) throw std::runtime_error("Failed to read Demucs GGUF metadata");

        const int architecture = key("general.architecture", GGUF_TYPE_STRING);
        if (std::string(gguf_get_val_str(metadata_.get(), architecture)) != "htdemucs" ||
            u32("stems.n_models") != 1 || u32("stems.audio_channels") != 2) {
            throw std::runtime_error("Unsupported Demucs GGUF architecture");
        }
        const int sources = key("stems.sources", GGUF_TYPE_ARRAY);
        const auto count = gguf_get_arr_n(metadata_.get(), sources);
        if (gguf_get_arr_type(metadata_.get(), sources) != GGUF_TYPE_STRING || (count != 4 && count != 6)) {
            throw std::runtime_error("Unsupported Demucs stem layout");
        }
        const char* names[] = {"drums", "bass", "other", "vocals", "guitar", "piano"};
        for (size_t i = 0; i < count; ++i) {
            if (std::string(gguf_get_arr_str(metadata_.get(), sources, i)) != names[i]) {
                throw std::runtime_error("Unexpected Demucs stem order");
            }
        }
        stem_count_ = static_cast<int>(count);

        std::unique_ptr<FILE, decltype(&fclose)> file(fopen(path.c_str(), "rb"), fclose);
        if (!file) throw std::runtime_error("Failed to open Demucs GGUF weights");
        buffer_.reset(ggml_backend_alloc_ctx_tensors(context_.get(), backend));
        if (!buffer_) throw std::runtime_error("Failed to allocate Demucs GGUF weights");

        std::vector<char> data;
        const auto data_offset = gguf_get_data_offset(metadata_.get());
        for (auto* tensor = ggml_get_first_tensor(context_.get()); tensor;
             tensor = ggml_get_next_tensor(context_.get(), tensor)) {
            const int index = gguf_find_tensor(metadata_.get(), tensor->name);
            if (index < 0) throw std::runtime_error("Missing Demucs GGUF tensor offset");
            const auto offset = gguf_get_tensor_offset(metadata_.get(), index);
            const auto max_offset = static_cast<size_t>(std::numeric_limits<off_t>::max());
            if (data_offset > max_offset || offset > max_offset - data_offset ||
                fseeko(file.get(), static_cast<off_t>(data_offset + offset), SEEK_SET) != 0) {
                throw std::runtime_error("Failed to seek Demucs GGUF tensor");
            }
            data.resize(ggml_nbytes(tensor));
            if (fread(data.data(), 1, data.size(), file.get()) != data.size()) {
                throw std::runtime_error("Incomplete Demucs GGUF tensor");
            }
            ggml_backend_tensor_set(tensor, data.data(), 0, data.size());
        }
    }

    int stem_count() const { return stem_count_; }

    uint32_t u32(const char* name) const {
        return gguf_get_val_u32(metadata_.get(), key(name, GGUF_TYPE_UINT32));
    }

    bool has(const std::string& name) const { return ggml_get_tensor(context_.get(), name.c_str()) != nullptr; }

    ggml_tensor* get(const std::string& name) const {
        auto* tensor = ggml_get_tensor(context_.get(), name.c_str());
        if (!tensor) throw std::runtime_error("Missing Demucs tensor: " + name);
        return tensor;
    }

private:
    int key(const char* name, gguf_type type) const {
        const int index = gguf_find_key(metadata_.get(), name);
        if (index < 0 || gguf_get_kv_type(metadata_.get(), index) != type) {
            throw std::runtime_error("Invalid Demucs GGUF key: " + std::string(name));
        }
        return index;
    }

    static void freeBuffer(ggml_backend_buffer_t buffer) noexcept {
        if (!buffer) return;
        try {
            ggml_backend_buffer_free(buffer);
        } catch (...) {
        }
    }

    int stem_count_ = 0;
    std::unique_ptr<ggml_context, decltype(&ggml_free)> context_{nullptr, ggml_free};
    std::unique_ptr<gguf_context, decltype(&gguf_free)> metadata_{nullptr, gguf_free};
    std::unique_ptr<ggml_backend_buffer, decltype(&freeBuffer)> buffer_{nullptr, freeBuffer};
};

} // namespace st
