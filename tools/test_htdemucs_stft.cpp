// c++ -std=c++17 -O2 tools/test_htdemucs_stft.cpp -o /tmp/test_htdemucs_stft && /tmp/test_htdemucs_stft
#include "../app/src/main/cpp/htdemucs/stft.h"
#include <cstdlib>

int main() {
    constexpr int length = 262144, nfft = 4096, hop = nfft / 4, pad = 3 * hop / 2;
    const st::FFT fft(nfft);
    std::vector<float> input(length);
    for (int i = 0; i < length; ++i) input[i] = (i % 7919 - 3959) / 4096.f;

    int frames = 0;
    const auto actual = st::htdemucs_spec(fft, input.data(), length, frames);
    if (frames != length / hop || actual.size() != size_t(frames) * (nfft / 2)) return EXIT_FAILURE;

    // 기존 구현처럼 Demucs 패딩 뒤에 STFT의 center 패딩을 하고 양쪽 두 프레임을 건너뛴다.
    const auto padded = st::reflect_pad(input.data(), length, pad, pad);
    const std::vector<float> audio(padded.begin(), padded.end());
    const auto centered = st::reflect_pad(audio.data(), audio.size(), nfft / 2, nfft / 2);
    const auto window = st::hann_periodic(nfft);
    std::vector<st::cplx> frame(nfft);
    for (int t = 0; t < frames; ++t) {
        for (int i = 0; i < nfft; ++i) frame[i] = centered[(t + 2) * hop + i] * window[i];
        fft.run(frame, false);
        for (int f = 0; f < nfft / 2; ++f) {
            if (actual[f * frames + t] != frame[f] * (1.0 / std::sqrt(nfft))) return EXIT_FAILURE;
        }
    }
}
