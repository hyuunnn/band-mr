#include "bs_roformer/inference.h"
#include "gguf_backend.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <limits>
#include <memory>
#include <stdexcept>
#include <string>
#include <sys/resource.h>
#include <vector>

namespace {

using SteadyClock = std::chrono::steady_clock;

constexpr int kSampleRate = 44100;
constexpr int kChannels = 2;
constexpr int kDefaultSegmentSamples = 176400; // 4.0s @ 44.1kHz (Tier.BS_ROFORMER_6)

const char* kStemNames[6] = {"bass", "drums", "other", "vocals", "guitar", "piano"};

double ElapsedMs(SteadyClock::time_point start, SteadyClock::time_point end) {
    return std::chrono::duration<double, std::milli>(end - start).count();
}

double ProcessCpuSec() {
    struct rusage ru {};
    if (getrusage(RUSAGE_SELF, &ru) != 0) return 0.0;
    const double u = static_cast<double>(ru.ru_utime.tv_sec) + static_cast<double>(ru.ru_utime.tv_usec) * 1e-6;
    const double s = static_cast<double>(ru.ru_stime.tv_sec) + static_cast<double>(ru.ru_stime.tv_usec) * 1e-6;
    return u + s;
}

double ReadProcStatusMiB(const char* key) {
    std::ifstream ifs("/proc/self/status");
    if (!ifs) return -1.0;
    std::string line;
    const size_t key_len = std::strlen(key);
    while (std::getline(ifs, line)) {
        if (line.compare(0, key_len, key) == 0) {
            long kb = 0;
            if (std::sscanf(line.c_str() + key_len, "%ld", &kb) == 1) {
                return static_cast<double>(kb) / 1024.0;
            }
        }
    }
    return -1.0;
}

double ReadBatteryTempC() {
    std::ifstream ifs("/sys/class/power_supply/battery/temp");
    if (!ifs) return std::numeric_limits<double>::quiet_NaN();
    long tenths = 0;
    if (!(ifs >> tenths)) return std::numeric_limits<double>::quiet_NaN();
    return static_cast<double>(tenths) / 10.0;
}

// Deterministic 44.1 kHz stereo musical-like synthetic signal (kick + bass + chords + vocal FM + hi-hat).
void GenerateSyntheticChunk(int chunk_idx, int segment_samples, std::vector<float>& interleaved) {
    interleaved.resize(static_cast<size_t>(segment_samples) * kChannels);
    constexpr double kTwoPi = 6.28318530717958647692;
    const int64_t base_sample = static_cast<int64_t>(chunk_idx) * segment_samples;
    uint32_t rng = 0x12345678u ^ static_cast<uint32_t>(chunk_idx * 2654435761u);

    for (int i = 0; i < segment_samples; ++i) {
        const double t = static_cast<double>(base_sample + i) / kSampleRate;
        const double beat_phase = std::fmod(t * 2.0, 1.0); // 120 BPM

        // Kick drum (pitch drop + exponential decay)
        const double kick_env = std::exp(-beat_phase * 14.0);
        const double kick_freq = 48.0 + 90.0 * std::exp(-beat_phase * 28.0);
        const double kick = 0.28 * kick_env * std::sin(kTwoPi * kick_freq * beat_phase);

        // Bass line (alternating roots)
        const double bass_f = (static_cast<int>(t) % 2 == 0) ? 82.41 : 110.0;
        const double bass = 0.20 * std::sin(kTwoPi * bass_f * t) + 0.08 * std::sin(kTwoPi * 2.0 * bass_f * t);

        // Stereo chord pad (guitar/piano-like harmonics)
        const double c_l = 0.12 * std::sin(kTwoPi * 261.63 * t) + 0.09 * std::sin(kTwoPi * 329.63 * t);
        const double c_r = 0.12 * std::sin(kTwoPi * 392.00 * t) + 0.09 * std::sin(kTwoPi * 523.25 * t);

        // Vocal-like FM formant
        const double vibrato = 4.5 * std::sin(kTwoPi * 5.2 * t);
        const double vocal = 0.16 * std::sin(kTwoPi * (440.0 * t + 0.35 * std::sin(kTwoPi * 880.0 * t)) + vibrato * 0.02);

        // Hi-hat burst on 8th notes
        const double hat_phase = std::fmod(t * 4.0, 1.0);
        rng = rng * 1664525u + 1013904223u;
        const double noise = (static_cast<double>(rng >> 8) / static_cast<double>(1u << 24)) * 2.0 - 1.0;
        const double hat = 0.08 * std::exp(-hat_phase * 35.0) * noise;

        const float l = static_cast<float>(std::clamp(kick + bass + c_l + vocal + hat * 0.8, -0.95, 0.95));
        const float r = static_cast<float>(std::clamp(kick + bass + c_r + vocal + hat * 1.1, -0.95, 0.95));
        interleaved[static_cast<size_t>(i) * 2 + 0] = l;
        interleaved[static_cast<size_t>(i) * 2 + 1] = r;
    }
}

uint16_t ReadU16LE(const uint8_t* p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

uint32_t ReadU32LE(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

void LoadStereoPcm16Wav(const std::string& path, std::vector<float>& out_interleaved) {
    std::ifstream ifs(path, std::ios::binary);
    if (!ifs) throw std::runtime_error("Cannot open WAV: " + path);
    uint8_t riff[12];
    if (!ifs.read(reinterpret_cast<char*>(riff), 12) ||
        std::memcmp(riff, "RIFF", 4) != 0 || std::memcmp(riff + 8, "WAVE", 4) != 0) {
        throw std::runtime_error("Not a RIFF/WAVE file: " + path);
    }

    uint16_t audio_fmt = 0;
    uint16_t channels = 0;
    uint32_t sample_rate = 0;
    uint16_t bits_per_sample = 0;
    std::vector<uint8_t> data_bytes;

    while (ifs) {
        uint8_t hdr[8];
        if (!ifs.read(reinterpret_cast<char*>(hdr), 8)) break;
        const uint32_t chunk_size = ReadU32LE(hdr + 4);
        if (std::memcmp(hdr, "fmt ", 4) == 0 && chunk_size >= 16) {
            std::vector<uint8_t> fmt(chunk_size);
            if (!ifs.read(reinterpret_cast<char*>(fmt.data()), chunk_size)) break;
            audio_fmt = ReadU16LE(fmt.data() + 0);
            channels = ReadU16LE(fmt.data() + 2);
            sample_rate = ReadU32LE(fmt.data() + 4);
            bits_per_sample = ReadU16LE(fmt.data() + 14);
        } else if (std::memcmp(hdr, "data", 4) == 0) {
            data_bytes.resize(chunk_size);
            if (!ifs.read(reinterpret_cast<char*>(data_bytes.data()), chunk_size)) {
                throw std::runtime_error("Truncated WAV data chunk: " + path);
            }
            break;
        } else {
            ifs.seekg(chunk_size, std::ios::cur);
        }
        if (chunk_size & 1u) ifs.seekg(1, std::ios::cur);
    }

    if (audio_fmt != 1 || channels != 2 || sample_rate != kSampleRate || bits_per_sample != 16) {
        throw std::runtime_error("WAV must be PCM16 stereo 44100 Hz: " + path);
    }
    const size_t n_samples = data_bytes.size() / 2;
    out_interleaved.resize(n_samples);
    const auto* pcm = reinterpret_cast<const int16_t*>(data_bytes.data());
    for (size_t i = 0; i < n_samples; ++i) {
        out_interleaved[i] = static_cast<float>(pcm[i]) / 32768.0f;
    }
}

void WriteStereoPcm16Wav(const std::string& path, const std::vector<float>& interleaved) {
    std::ofstream ofs(path, std::ios::binary);
    if (!ofs) throw std::runtime_error("Cannot create WAV: " + path);

    const uint32_t data_bytes = static_cast<uint32_t>(interleaved.size() * sizeof(int16_t));
    const uint32_t riff_size = 36 + data_bytes;
    const uint16_t audio_fmt = 1;
    const uint16_t channels = 2;
    const uint32_t sample_rate = kSampleRate;
    const uint32_t byte_rate = sample_rate * channels * 2;
    const uint16_t block_align = channels * 2;
    const uint16_t bits = 16;

    auto write_u16 = [&](uint16_t v) {
        uint8_t b[2] = {static_cast<uint8_t>(v & 0xff), static_cast<uint8_t>((v >> 8) & 0xff)};
        ofs.write(reinterpret_cast<const char*>(b), 2);
    };
    auto write_u32 = [&](uint32_t v) {
        uint8_t b[4] = {
            static_cast<uint8_t>(v & 0xff),
            static_cast<uint8_t>((v >> 8) & 0xff),
            static_cast<uint8_t>((v >> 16) & 0xff),
            static_cast<uint8_t>((v >> 24) & 0xff),
        };
        ofs.write(reinterpret_cast<const char*>(b), 4);
    };

    ofs.write("RIFF", 4);
    write_u32(riff_size);
    ofs.write("WAVEfmt ", 8);
    write_u32(16);
    write_u16(audio_fmt);
    write_u16(channels);
    write_u32(sample_rate);
    write_u32(byte_rate);
    write_u16(block_align);
    write_u16(bits);
    ofs.write("data", 4);
    write_u32(data_bytes);

    std::vector<int16_t> pcm(interleaved.size());
    for (size_t i = 0; i < interleaved.size(); ++i) {
        const float clamped = std::clamp(interleaved[i], -1.0f, 1.0f);
        const long q = std::lround(static_cast<double>(clamped) * 32767.0);
        pcm[i] = static_cast<int16_t>(std::clamp<long>(q, -32768, 32767));
    }
    ofs.write(reinterpret_cast<const char*>(pcm.data()), data_bytes);
}

int16_t FloatToPcm16(float x) {
    const float clamped = std::clamp(x, -1.0f, 1.0f);
    const long q = std::lround(static_cast<double>(clamped) * 32767.0);
    return static_cast<int16_t>(std::clamp<long>(q, -32768, 32767));
}

struct CompareStats {
    size_t count = 0;
    size_t diff_bytes = 0;
    size_t non_finite_ref = 0;
    size_t non_finite_test = 0;
    double max_abs = 0.0;
    double sum_ref2 = 0.0;
    double sum_err2 = 0.0;
    double sum_ref = 0.0;
    double sum_test = 0.0;
    double sum_test2 = 0.0;
    double sum_prod = 0.0;
    int max_lsb = 0;
    int64_t sum_lsb = 0;

    void Add(float a, float b) {
        ++count;
        if (std::memcmp(&a, &b, sizeof(float)) != 0) diff_bytes += sizeof(float);
        if (!std::isfinite(a)) ++non_finite_ref;
        if (!std::isfinite(b)) ++non_finite_test;
        if (!std::isfinite(a) || !std::isfinite(b)) return;
        const double da = static_cast<double>(a);
        const double db = static_cast<double>(b);
        const double err = da - db;
        const double abs_err = std::fabs(err);
        if (abs_err > max_abs) max_abs = abs_err;
        sum_ref2 += da * da;
        sum_err2 += err * err;
        sum_ref += da;
        sum_test += db;
        sum_test2 += db * db;
        sum_prod += da * db;
        const int lsb = std::abs(static_cast<int>(FloatToPcm16(a)) - static_cast<int>(FloatToPcm16(b)));
        if (lsb > max_lsb) max_lsb = lsb;
        sum_lsb += lsb;
    }

    void Print(const char* label) const {
        const double snr_db = (sum_err2 == 0.0)
            ? std::numeric_limits<double>::infinity()
            : 10.0 * std::log10((sum_ref2 + 1e-30) / sum_err2);
        const double n = static_cast<double>(count > 0 ? count : 1);
        const double mean_a = sum_ref / n;
        const double mean_b = sum_test / n;
        const double cov = sum_prod / n - mean_a * mean_b;
        const double var_a = std::max(0.0, sum_ref2 / n - mean_a * mean_a);
        const double var_b = std::max(0.0, sum_test2 / n - mean_b * mean_b);
        const double corr = (var_a > 0.0 && var_b > 0.0) ? cov / std::sqrt(var_a * var_b) : 1.0;
        const double mean_lsb = static_cast<double>(sum_lsb) / n;
        std::printf("%-8s n=%zu diff_bytes=%zu max_abs=%.3e snr_db=%.2f r=%.10f max_lsb=%d mean_lsb=%.4f non_finite=%zu/%zu\n",
                    label, count, diff_bytes, max_abs, snr_db, corr, max_lsb, mean_lsb,
                    non_finite_ref, non_finite_test);
    }
};

int RunCompare(const std::string& ref_path, const std::string& test_path, int num_stems, int segment_samples) {
    std::ifstream fref(ref_path, std::ios::binary | std::ios::ate);
    std::ifstream ftest(test_path, std::ios::binary | std::ios::ate);
    if (!fref || !ftest) {
        std::fprintf(stderr, "Failed to open dump files: %s / %s\n", ref_path.c_str(), test_path.c_str());
        return 1;
    }
    const std::streamsize sz_ref = fref.tellg();
    const std::streamsize sz_test = ftest.tellg();
    if (sz_ref != sz_test || (sz_ref % sizeof(float)) != 0) {
        std::fprintf(stderr, "Dump size mismatch: ref=%lld test=%lld\n",
                     (long long)sz_ref, (long long)sz_test);
        return 1;
    }
    fref.seekg(0);
    ftest.seekg(0);
    const size_t n_floats = static_cast<size_t>(sz_ref) / sizeof(float);
    std::vector<float> ref(n_floats), test(n_floats);
    fref.read(reinterpret_cast<char*>(ref.data()), sz_ref);
    ftest.read(reinterpret_cast<char*>(test.data()), sz_test);

    const size_t stem_stride = static_cast<size_t>(segment_samples) * kChannels;
    const size_t chunk_floats = stem_stride * static_cast<size_t>(num_stems);
    const size_t n_chunks = (chunk_floats > 0 && (n_floats % chunk_floats) == 0) ? (n_floats / chunk_floats) : 0;

    CompareStats total;
    std::vector<CompareStats> by_stem(static_cast<size_t>(num_stems));
    if (n_chunks > 0) {
        for (size_t c = 0; c < n_chunks; ++c) {
            for (int s = 0; s < num_stems; ++s) {
                const size_t base = c * chunk_floats + static_cast<size_t>(s) * stem_stride;
                for (size_t i = 0; i < stem_stride; ++i) {
                    const float a = ref[base + i];
                    const float b = test[base + i];
                    total.Add(a, b);
                    by_stem[static_cast<size_t>(s)].Add(a, b);
                }
            }
        }
        for (int s = 0; s < num_stems; ++s) {
            const char* name = (s < 6) ? kStemNames[s] : "stem";
            by_stem[static_cast<size_t>(s)].Print(name);
        }
    } else {
        for (size_t i = 0; i < n_floats; ++i) total.Add(ref[i], test[i]);
    }
    total.Print("TOTAL");
    return 0;
}

void PrintUsage(const char* argv0) {
    std::fprintf(stderr,
        "Usage:\n"
        "  %s --model <path> [--backend hexagon|cpu] [--threads 4] [--segment 176400]\n"
        "     [--chunks 2] [--wav <in.wav>] [--dump-out <out.f32>] [--dump-wav-dir <dir>]\n"
        "     [--repeat-init <N>]\n"
        "  %s --compare <ref.f32> <test.f32> [--stems 6] [--segment 176400]\n"
        "\n"
        "Env flags for Hexagon A/B:\n"
        "  BANDMR_HEXAGON_SPLIT_QKV=0|1     (default 0: single QKV matmul for HMX tiling)\n"
        "  BANDMR_HEXAGON_KV_F16=0|1        (default 1: cast K/V to F16 for HTP FA)\n"
        "  BANDMR_HEXAGON_CONT_Q=0|1        (default 0: direct view Q into HTP FA)\n"
        "  BANDMR_HEXAGON_PREPACK_BANDS=0|1 (default 1: contiguous band_in for MaskEstimator)\n"
        "  GGML_HEXAGON_OPLOWER=0|1         (ggml-hexagon internal F32->F16 lowering)\n",
        argv0, argv0);
}

} // namespace

int main(int argc, char** argv) {
    std::string model_path;
    std::string backend_str = "hexagon";
    std::string wav_path;
    std::string dump_out_path;
    std::string dump_wav_dir;
    std::string compare_ref;
    std::string compare_test;
    int threads = 4;
    int segment_samples = kDefaultSegmentSamples;
    int chunks = 2;
    int repeat_init = 0;
    int stems_for_compare = 6;

    for (int i = 1; i < argc; ++i) {
        const std::string arg = argv[i];
        auto next = [&](const char* opt) -> std::string {
            if (i + 1 >= argc) throw std::runtime_error(std::string("Missing value for ") + opt);
            return argv[++i];
        };
        if (arg == "--model") model_path = next("--model");
        else if (arg == "--backend") backend_str = next("--backend");
        else if (arg == "--threads") threads = std::stoi(next("--threads"));
        else if (arg == "--segment") segment_samples = std::stoi(next("--segment"));
        else if (arg == "--chunks") chunks = std::stoi(next("--chunks"));
        else if (arg == "--wav") wav_path = next("--wav");
        else if (arg == "--dump-out") dump_out_path = next("--dump-out");
        else if (arg == "--dump-wav-dir") dump_wav_dir = next("--dump-wav-dir");
        else if (arg == "--repeat-init") repeat_init = std::stoi(next("--repeat-init"));
        else if (arg == "--stems") stems_for_compare = std::stoi(next("--stems"));
        else if (arg == "--compare") {
            compare_ref = next("--compare");
            compare_test = next("--compare");
        } else if (arg == "-h" || arg == "--help") {
            PrintUsage(argv[0]);
            return 0;
        } else {
            std::fprintf(stderr, "Unknown argument: %s\n", arg.c_str());
            PrintUsage(argv[0]);
            return 2;
        }
    }

    try {
        if (!compare_ref.empty()) {
            return RunCompare(compare_ref, compare_test, stems_for_compare, segment_samples);
        }
        if (model_path.empty()) {
            PrintUsage(argv[0]);
            return 2;
        }

        int backend_kind = kGgufBackendHexagon;
        if (backend_str == "hexagon") backend_kind = kGgufBackendHexagon;
        else if (backend_str == "cpu") backend_kind = kGgufBackendCpu;
        else throw std::runtime_error("Unsupported --backend: " + backend_str);

        std::vector<float> wav_interleaved;
        if (!wav_path.empty()) {
            LoadStereoPcm16Wav(wav_path, wav_interleaved);
            std::printf("Loaded WAV: %s (%zu stereo frames)\n", wav_path.c_str(), wav_interleaved.size() / 2);
        }

        const size_t chunk_floats = static_cast<size_t>(segment_samples) * kChannels;

        // Session residual memory / repeated init-destroy test
        if (repeat_init > 0) {
            std::printf("== Repeat Init/Destroy Test (N=%d, backend=%s) ==\n", repeat_init, backend_str.c_str());
            std::printf("before_all: VmRSS=%.2f MiB VmHWM=%.2f MiB\n",
                        ReadProcStatusMiB("VmRSS:"), ReadProcStatusMiB("VmHWM:"));
            std::vector<float> in_chunk;
            GenerateSyntheticChunk(0, segment_samples, in_chunk);
            for (int r = 0; r < repeat_init; ++r) {
                const auto t0 = SteadyClock::now();
                {
                    Inference engine(model_path, backend_kind, threads);
                    const auto t1 = SteadyClock::now();
                    std::vector<float> out(static_cast<size_t>(engine.GetNumStems()) * chunk_floats);
                    engine.ProcessChunkInto(in_chunk.data(), in_chunk.size(), out.data(), out.size());
                    const auto t2 = SteadyClock::now();
                    std::printf("iter=%d active: init=%.2f ms chunk=%.2f ms VmRSS=%.2f MiB VmHWM=%.2f MiB\n",
                                r + 1, ElapsedMs(t0, t1), ElapsedMs(t1, t2),
                                ReadProcStatusMiB("VmRSS:"), ReadProcStatusMiB("VmHWM:"));
                }
                std::printf("iter=%d after_free: VmRSS=%.2f MiB VmHWM=%.2f MiB\n",
                            r + 1, ReadProcStatusMiB("VmRSS:"), ReadProcStatusMiB("VmHWM:"));
                std::fflush(stdout);
            }
            return 0;
        }

        const double start_temp = ReadBatteryTempC();
        std::printf("Start: backend=%s threads=%d segment=%d chunks=%d temp=%.1fC VmRSS=%.2f MiB\n",
                    backend_str.c_str(), threads, segment_samples, chunks, start_temp, ReadProcStatusMiB("VmRSS:"));
        std::fflush(stdout);

        const auto t_init0 = SteadyClock::now();
        auto engine = std::make_unique<Inference>(model_path, backend_kind, threads);
        const auto t_init1 = SteadyClock::now();
        const int num_stems = engine->GetNumStems();
        std::printf("INIT: %.2f ms backend_name=%s stems=%d sr=%d VmRSS=%.2f MiB VmHWM=%.2f MiB\n",
                    ElapsedMs(t_init0, t_init1), engine->GetBackendName(), num_stems, engine->GetSampleRate(),
                    ReadProcStatusMiB("VmRSS:"), ReadProcStatusMiB("VmHWM:"));
        std::fflush(stdout);

        std::ofstream dump_ofs;
        if (!dump_out_path.empty()) {
            dump_ofs.open(dump_out_path, std::ios::binary);
            if (!dump_ofs) throw std::runtime_error("Cannot open --dump-out: " + dump_out_path);
        }

        std::vector<std::vector<float>> stem_wav_accum;
        if (!dump_wav_dir.empty()) {
            stem_wav_accum.resize(static_cast<size_t>(num_stems));
        }

        std::vector<float> in_chunk(chunk_floats);
        std::vector<float> out_stems(static_cast<size_t>(num_stems) * chunk_floats);

        double total_ms = 0.0;
        double min_ms = std::numeric_limits<double>::infinity();
        double max_ms = 0.0;
        size_t total_non_finite = 0;

        for (int c = 0; c < chunks; ++c) {
            if (!wav_interleaved.empty()) {
                std::fill(in_chunk.begin(), in_chunk.end(), 0.0f);
                const size_t offset = static_cast<size_t>(c) * chunk_floats;
                if (offset < wav_interleaved.size()) {
                    const size_t avail = std::min(chunk_floats, wav_interleaved.size() - offset);
                    std::memcpy(in_chunk.data(), wav_interleaved.data() + offset, avail * sizeof(float));
                }
            } else {
                GenerateSyntheticChunk(c, segment_samples, in_chunk);
            }

            const auto tc0 = SteadyClock::now();
            const size_t written = engine->ProcessChunkInto(
                in_chunk.data(), in_chunk.size(), out_stems.data(), out_stems.size());
            const auto tc1 = SteadyClock::now();
            const double ms = ElapsedMs(tc0, tc1);

            size_t non_finite = 0;
            for (size_t i = 0; i < written; ++i) {
                if (!std::isfinite(out_stems[i])) ++non_finite;
            }
            total_non_finite += non_finite;
            total_ms += ms;
            min_ms = std::min(min_ms, ms);
            max_ms = std::max(max_ms, ms);

            if (dump_ofs) {
                dump_ofs.write(reinterpret_cast<const char*>(out_stems.data()),
                               static_cast<std::streamsize>(written * sizeof(float)));
            }
            if (!dump_wav_dir.empty()) {
                for (int s = 0; s < num_stems; ++s) {
                    const float* base = out_stems.data() + static_cast<size_t>(s) * chunk_floats;
                    auto& dst = stem_wav_accum[static_cast<size_t>(s)];
                    dst.insert(dst.end(), base, base + chunk_floats);
                }
            }

            std::printf("CHUNK %d/%d: %.2f ms cpu_sec=%.3f non_finite=%zu temp=%.1fC VmRSS=%.2f MiB VmHWM=%.2f MiB\n",
                        c + 1, chunks, ms, ProcessCpuSec(), non_finite, ReadBatteryTempC(),
                        ReadProcStatusMiB("VmRSS:"), ReadProcStatusMiB("VmHWM:"));
            std::fflush(stdout);
        }

        const double rss_before_free = ReadProcStatusMiB("VmRSS:");
        engine.reset();
        const double rss_after_free = ReadProcStatusMiB("VmRSS:");

        if (!dump_wav_dir.empty()) {
            for (int s = 0; s < num_stems; ++s) {
                const char* name = (s < 6) ? kStemNames[s] : "stem";
                const std::string out_path = dump_wav_dir + "/" + name + ".wav";
                WriteStereoPcm16Wav(out_path, stem_wav_accum[static_cast<size_t>(s)]);
            }
            std::printf("Wrote %d stem WAVs to %s\n", num_stems, dump_wav_dir.c_str());
        }

        std::printf("SUMMARY: chunks=%d total=%.2f ms avg=%.2f ms min=%.2f ms max=%.2f ms "
                    "non_finite=%zu VmHWM=%.2f MiB VmRSS(before_free=%.2f -> after_free=%.2f MiB)\n",
                    chunks, total_ms, chunks > 0 ? total_ms / chunks : 0.0, min_ms, max_ms,
                    total_non_finite, ReadProcStatusMiB("VmHWM:"), rss_before_free, rss_after_free);
        return total_non_finite == 0 ? 0 : 1;
    } catch (const std::exception& e) {
        std::fprintf(stderr, "ERROR: %s\n", e.what());
        return 1;
    }
}
