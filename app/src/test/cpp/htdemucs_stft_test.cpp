// Host C++ regression test for app/src/main/cpp/htdemucs/stft.h.
// Compares the packed float Real-FFT DemucsStftPlan against an independent double-precision
// complex radix-2 reference matching the pre-PR #24 HTDemucs STFT/iSTFT implementation.
#include "htdemucs/stft.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <stdexcept>
#include <vector>

namespace {

using Cplx = std::complex<double>;
constexpr double kPi = 3.14159265358979323846;

void ref_fft(std::vector<Cplx>& a, bool inverse) {
    const size_t n = a.size();
    for (size_t i = 1, j = 0; i < n; ++i) {
        size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(a[i], a[j]);
    }
    const double sign = inverse ? 1.0 : -1.0;
    for (size_t len = 2; len <= n; len <<= 1) {
        const double ang = sign * 2.0 * kPi / static_cast<double>(len);
        const Cplx wlen(std::cos(ang), std::sin(ang));
        for (size_t i = 0; i < n; i += len) {
            Cplx w(1.0, 0.0);
            for (size_t j = 0; j < len / 2; ++j) {
                const Cplx u = a[i + j];
                const Cplx v = a[i + j + len / 2] * w;
                a[i + j] = u + v;
                a[i + j + len / 2] = u - v;
                w *= wlen;
            }
        }
    }
    if (inverse) {
        for (auto& z : a) z /= static_cast<double>(n);
    }
}

std::vector<double> ref_reflect_pad(const float* x, int n, int left, int right) {
    std::vector<double> out(static_cast<size_t>(left + n + right));
    for (int i = 0; i < left; ++i) out[static_cast<size_t>(i)] = x[left - i];
    for (int i = 0; i < n; ++i) out[static_cast<size_t>(left + i)] = x[i];
    for (int i = 0; i < right; ++i) out[static_cast<size_t>(left + n + i)] = x[n - 2 - i];
    return out;
}

void ref_spec(const float* x, int length, int nfft, std::vector<float>& out_re, std::vector<float>& out_im) {
    const int hl = nfft / 4;
    const int F = nfft / 2;
    const int pad = hl / 2 * 3;
    const int n_frames = (length + hl - 1) / hl;
    const int right_pad = pad + n_frames * hl - length;
    const auto padded = ref_reflect_pad(x, length, pad, right_pad);

    std::vector<double> win(static_cast<size_t>(nfft));
    for (int i = 0; i < nfft; ++i) win[static_cast<size_t>(i)] = 0.5 - 0.5 * std::cos(2.0 * kPi * i / nfft);
    const double inv_sqrt_n = 1.0 / std::sqrt(static_cast<double>(nfft));

    out_re.resize(static_cast<size_t>(F) * static_cast<size_t>(n_frames));
    out_im.resize(static_cast<size_t>(F) * static_cast<size_t>(n_frames));
    std::vector<Cplx> buf(static_cast<size_t>(nfft));
    for (int t = 0; t < n_frames; ++t) {
        const size_t off = static_cast<size_t>(t) * static_cast<size_t>(hl);
        for (int i = 0; i < nfft; ++i) buf[static_cast<size_t>(i)] = Cplx(padded[off + i] * win[i], 0.0);
        ref_fft(buf, false);
        for (int f = 0; f < F; ++f) {
            out_re[static_cast<size_t>(f) * n_frames + t] = static_cast<float>(buf[f].real() * inv_sqrt_n);
            out_im[static_cast<size_t>(f) * n_frames + t] = static_cast<float>(buf[f].imag() * inv_sqrt_n);
        }
    }
}

void ref_ispec(const float* in_re, const float* in_im, int length, int nfft,
               double sd, double mean, const float* time_branch, double sdt, double meant,
               std::vector<float>& out) {
    const int hl = nfft / 4;
    const int F = nfft / 2;
    const int pad = hl / 2 * 3;
    const int n_frames = (length + hl - 1) / hl;
    const int frames_ispec = n_frames + 4;
    const size_t full_len = static_cast<size_t>(nfft) + static_cast<size_t>(hl) * (frames_ispec - 1);

    std::vector<double> win(static_cast<size_t>(nfft));
    for (int i = 0; i < nfft; ++i) win[static_cast<size_t>(i)] = 0.5 - 0.5 * std::cos(2.0 * kPi * i / nfft);
    const double sqrt_n = std::sqrt(static_cast<double>(nfft));

    std::vector<double> y(full_len, 0.0);
    std::vector<double> env(full_len, 0.0);
    for (int t = 0; t < frames_ispec; ++t) {
        const size_t off = static_cast<size_t>(t) * static_cast<size_t>(hl);
        for (int i = 0; i < nfft; ++i) env[off + i] += win[i] * win[i];
    }

    std::vector<Cplx> buf(static_cast<size_t>(nfft));
    for (int st = 0; st < n_frames; ++st) {
        buf[0] = Cplx(static_cast<double>(in_re[st]) * sd + mean, 0.0);
        buf[static_cast<size_t>(F)] = Cplx(0.0, 0.0); // Nyquist zero-padded
        for (int f = 1; f < F; ++f) {
            const double re = static_cast<double>(in_re[static_cast<size_t>(f) * n_frames + st]) * sd + mean;
            const double im = static_cast<double>(in_im[static_cast<size_t>(f) * n_frames + st]) * sd + mean;
            buf[static_cast<size_t>(f)] = Cplx(re, im);
            buf[static_cast<size_t>(nfft - f)] = Cplx(re, -im);
        }
        ref_fft(buf, true);
        const size_t off = static_cast<size_t>(st + 2) * static_cast<size_t>(hl);
        for (int i = 0; i < nfft; ++i) y[off + i] += buf[i].real() * sqrt_n * win[i];
    }

    const size_t crop_start = static_cast<size_t>(F) + static_cast<size_t>(pad);
    out.resize(static_cast<size_t>(length));
    for (int i = 0; i < length; ++i) {
        const size_t j = crop_start + static_cast<size_t>(i);
        const double spec_val = env[j] > 1e-11 ? y[j] / env[j] : 0.0;
        out[static_cast<size_t>(i)] =
            static_cast<float>(static_cast<double>(time_branch[i]) * sdt + meant + spec_val);
    }
}

struct Metrics {
    double snr_db = 0.0;
    double max_abs = 0.0;
    int max_lsb = 0;
};

int16_t to_pcm16(float v) {
    const float clamped = std::clamp(v, -1.0f, 0.9999f);
    return static_cast<int16_t>(clamped * 32767.0f);
}

Metrics compare(const std::vector<float>& ref, const std::vector<float>& got, const char* label) {
    if (ref.size() != got.size()) {
        fprintf(stderr, "FAIL [%s]: size mismatch ref=%zu got=%zu\n", label, ref.size(), got.size());
        std::exit(1);
    }
    double sig_e = 0.0, err_e = 0.0, max_abs = 0.0;
    int max_lsb = 0;
    for (size_t i = 0; i < ref.size(); ++i) {
        if (!std::isfinite(got[i])) {
            fprintf(stderr, "FAIL [%s]: non-finite value at %zu\n", label, i);
            std::exit(1);
        }
        const double r = ref[i];
        const double d = static_cast<double>(got[i]) - r;
        sig_e += r * r;
        err_e += d * d;
        max_abs = std::max(max_abs, std::abs(d));
        const int lsb = std::abs(static_cast<int>(to_pcm16(got[i])) - static_cast<int>(to_pcm16(ref[i])));
        max_lsb = std::max(max_lsb, lsb);
    }
    const double snr = err_e == 0.0 ? 999.0 : 10.0 * std::log10(sig_e / err_e);
    return {snr, max_abs, max_lsb};
}

std::vector<float> make_signal(int length, uint32_t seed) {
    std::vector<float> x(static_cast<size_t>(length));
    uint32_t s = seed;
    for (int i = 0; i < length; ++i) {
        s = s * 1664525u + 1013904223u;
        const float noise = (static_cast<float>(s >> 8) / static_cast<float>(1u << 24) - 0.5f) * 0.15f;
        const double t = static_cast<double>(i) / 44100.0;
        const double tone = 0.30 * std::sin(2.0 * kPi * 220.0 * t)
                          + 0.20 * std::cos(2.0 * kPi * (880.0 + 400.0 * t) * t);
        const float impulse = (i % 16384 == 100) ? 0.45f : 0.0f;
        x[static_cast<size_t>(i)] = static_cast<float>(tone) + noise + impulse;
    }
    return x;
}

void check_case(const char* name, int nfft, int length) {
    const auto sig = make_signal(length, 0x12345678u ^ static_cast<uint32_t>(length));
    const auto time_branch = make_signal(length, 0x9ABCDEF0u ^ static_cast<uint32_t>(length));
    const st::DemucsStftPlan plan(nfft, length);
    const int T = plan.n_frames();
    const int F = nfft / 2;

    std::vector<float> ref_re, ref_im;
    ref_spec(sig.data(), length, nfft, ref_re, ref_im);

    std::vector<float> got_re(static_cast<size_t>(F) * T), got_im(static_cast<size_t>(F) * T);
    st::DemucsStftScratch scratch;
    plan.spec_into(sig.data(), got_re.data(), got_im.data(), scratch);

    const auto m_re = compare(ref_re, got_re, "spec_re");
    const auto m_im = compare(ref_im, got_im, "spec_im");
    if (m_re.snr_db < 125.0 || m_im.snr_db < 125.0 || m_re.max_abs > 1e-5 || m_im.max_abs > 1e-5) {
        fprintf(stderr, "FAIL [%s] spec: re_snr=%.2f im_snr=%.2f re_max=%.3e im_max=%.3e\n",
                name, m_re.snr_db, m_im.snr_db, m_re.max_abs, m_im.max_abs);
        std::exit(1);
    }

    // Denormalised ispec + time_branch (mirrors HTDemucs::Impl::run).
    // Inject non-zero DC imaginary values to verify c2r ignores f=0 imag just like the model path.
    auto ispec_im = got_im;
    for (int t = 0; t < T; ++t) ispec_im[static_cast<size_t>(t)] = 10.0f;
    const double sd = 0.73, mean = -0.02, sdt = 0.41, meant = 0.01;
    std::vector<float> ref_out, got_out(static_cast<size_t>(length));
    ref_ispec(got_re.data(), ispec_im.data(), length, nfft, sd, mean, time_branch.data(), sdt, meant, ref_out);
    plan.ispec_into(got_re.data(), ispec_im.data(), sd, mean, time_branch.data(), sdt, meant, got_out.data(), scratch);

    const auto m_out = compare(ref_out, got_out, "ispec");
    if (m_out.snr_db < 125.0 || m_out.max_abs > 1e-5 || m_out.max_lsb > 1) {
        fprintf(stderr, "FAIL [%s] ispec: snr=%.2f max=%.3e max_lsb=%d\n",
                name, m_out.snr_db, m_out.max_abs, m_out.max_lsb);
        std::exit(1);
    }

    // Independent interior roundtrip (ispec(spec(x)) ~= x) on Nyquist-free tones to catch
    // any scaling/crop bug that could otherwise be shared between stft.h and the reference.
    // Guard nfft >= 64 so the Hann window main lobe has negligible leakage into the dropped Nyquist bin.
    const int hl = nfft / 4;
    if (nfft >= 64 && length > 4 * hl) {
        std::vector<float> smooth(static_cast<size_t>(length));
        for (int i = 0; i < length; ++i) {
            const double t = static_cast<double>(i) / 44100.0;
            smooth[static_cast<size_t>(i)] = static_cast<float>(
                0.4 * std::sin(2.0 * kPi * 220.0 * t) + 0.3 * std::cos(2.0 * kPi * 660.0 * t));
        }
        std::vector<float> rt_re(static_cast<size_t>(F) * T), rt_im(static_cast<size_t>(F) * T);
        std::vector<float> rt_out(static_cast<size_t>(length)), zeros(static_cast<size_t>(length), 0.0f);
        plan.spec_into(smooth.data(), rt_re.data(), rt_im.data(), scratch);
        plan.ispec_into(rt_re.data(), rt_im.data(), 1.0, 0.0, zeros.data(), 0.0, 0.0, rt_out.data(), scratch);
        const int lo = 2 * hl, hi = length - 2 * hl;
        std::vector<float> sub_ref(smooth.begin() + lo, smooth.begin() + hi);
        std::vector<float> sub_got(rt_out.begin() + lo, rt_out.begin() + hi);
        const auto m_rt = compare(sub_ref, sub_got, "roundtrip");
        if (m_rt.snr_db < 120.0 || m_rt.max_lsb > 1) {
            fprintf(stderr, "FAIL [%s] roundtrip: snr=%.2f max_lsb=%d\n", name, m_rt.snr_db, m_rt.max_lsb);
            std::exit(1);
        }
    }

    // Scratch reuse determinism: second signal with reused scratch must match fresh scratch bit-for-bit.
    const auto sig2 = make_signal(length, 0xCAFEBABEu);
    std::vector<float> re_reused(static_cast<size_t>(F) * T), im_reused(static_cast<size_t>(F) * T);
    std::vector<float> re_fresh(static_cast<size_t>(F) * T), im_fresh(static_cast<size_t>(F) * T);
    std::vector<float> out_reused(static_cast<size_t>(length)), out_fresh(static_cast<size_t>(length));
    st::DemucsStftScratch fresh_scratch;
    plan.spec_into(sig2.data(), re_reused.data(), im_reused.data(), scratch);
    plan.spec_into(sig2.data(), re_fresh.data(), im_fresh.data(), fresh_scratch);
    plan.ispec_into(re_reused.data(), im_reused.data(), 1.0, 0.0, time_branch.data(), 0.0, 0.0, out_reused.data(), scratch);
    plan.ispec_into(re_fresh.data(), im_fresh.data(), 1.0, 0.0, time_branch.data(), 0.0, 0.0, out_fresh.data(), fresh_scratch);
    if (re_reused != re_fresh || im_reused != im_fresh || out_reused != out_fresh) {
        fprintf(stderr, "FAIL [%s] scratch reuse not bit-identical to fresh scratch\n", name);
        std::exit(1);
    }

    printf("PASS [%s]: spec SNR=%.1f/%.1f dB, ispec SNR=%.1f dB (max_lsb=%d)\n",
           name, m_re.snr_db, m_im.snr_db, m_out.snr_db, m_out.max_lsb);
}

void check_invalid_args() {
    auto expect_throw = [](const char* label, auto fn) {
        bool threw = false;
        try {
            fn();
        } catch (const std::exception&) {
            threw = true;
        }
        if (!threw) {
            fprintf(stderr, "FAIL [%s]: expected exception\n", label);
            std::exit(1);
        }
    };
    expect_throw("nfft=4", [] { st::DemucsStftPlan(4, 262144); });
    expect_throw("nfft=3000", [] { st::DemucsStftPlan(3000, 262144); });
    expect_throw("length=0", [] { st::DemucsStftPlan(4096, 0); });
    expect_throw("length<=pad", [] { st::DemucsStftPlan(4096, 1536); });
    expect_throw("length<=right_pad", [] { st::DemucsStftPlan(4096, 1537); });
    printf("PASS [invalid_args]: all 5 guard checks threw as expected\n");
}

} // namespace

int main() {
    check_case("prod_4096_262144", 4096, 262144);
    check_case("non_multiple_4096_12345", 4096, 12345);
    check_case("small_nfft_8_64", 8, 64);
    check_invalid_args();
    return 0;
}
