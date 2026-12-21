// HTDemucs STFT and iSTFT adapted from stems.cpp (MIT).
// See the root THIRD_PARTY_NOTICES.md for attribution.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstring>
#include <stdexcept>
#include <vector>

namespace st {

// Packed N/2-point float radix-2 Real-FFT/IRFFT using split real/imag arrays (SoA)
// so ARM64 NEON auto-vectorizes butterfly stages without interleaved complex overhead.
class RealFFT {
public:
    explicit RealFFT(int n) : n_(n), half_(n / 2) {
        if (n < 4 || (n & (n - 1)) != 0) {
            throw std::invalid_argument("RealFFT size must be a power of two >= 4");
        }
        rev_.resize(static_cast<size_t>(half_));
        tw_re_.resize(static_cast<size_t>(half_ - 1));
        tw_im_.resize(static_cast<size_t>(half_ - 1));
        rtw_re_.resize(static_cast<size_t>(half_ / 2 + 1));
        rtw_im_.resize(static_cast<size_t>(half_ / 2 + 1));
        int bits = 0;
        while ((1 << bits) < half_) bits++;
        for (int i = 0; i < half_; ++i) {
            int r = 0;
            for (int b = 0; b < bits; ++b) r |= ((i >> b) & 1) << (bits - 1 - b);
            rev_[i] = r;
        }
        for (int half_len = 1; half_len < half_; half_len <<= 1) {
            const int len = half_len << 1;
            const int off = half_len - 1;
            const double step = -2.0 * M_PI / static_cast<double>(len);
            for (int j = 0; j < half_len; ++j) {
                const double angle = step * j;
                tw_re_[off + j] = static_cast<float>(std::cos(angle));
                tw_im_[off + j] = static_cast<float>(std::sin(angle));
            }
        }
        const double rstep = -2.0 * M_PI / static_cast<double>(n_);
        for (int k = 0; k <= half_ / 2; ++k) {
            const double angle = rstep * k;
            rtw_re_[k] = static_cast<float>(std::cos(angle));
            rtw_im_[k] = static_cast<float>(std::sin(angle));
        }
    }

    int size() const { return n_; }
    int half_size() const { return half_; }
    const int* bit_rev() const { return rev_.data(); }
    const float* rtw_re() const { return rtw_re_.data(); }
    const float* rtw_im() const { return rtw_im_.data(); }

    // Runs an in-place M = N/2 complex FFT on bit-reversed SoA buffers (re, im).
    void fft_forward_bitrev(float* __restrict re, float* __restrict im) const {
        for (int i = 0; i < half_; i += 2) {
            const float ur = re[i], ui = im[i];
            const float vr = re[i + 1], vi = im[i + 1];
            re[i] = ur + vr;
            im[i] = ui + vi;
            re[i + 1] = ur - vr;
            im[i + 1] = ui - vi;
        }
        for (int half_len = 2; half_len < half_; half_len <<= 1) {
            const int len = half_len << 1;
            const float* __restrict wr_ptr = tw_re_.data() + (half_len - 1);
            const float* __restrict wi_ptr = tw_im_.data() + (half_len - 1);
            for (int i = 0; i < half_; i += len) {
                float* __restrict r0 = re + i;
                float* __restrict i0 = im + i;
                float* __restrict r1 = r0 + half_len;
                float* __restrict i1 = i0 + half_len;
                for (int j = 0; j < half_len; ++j) {
                    const float wr = wr_ptr[j];
                    const float wi = wi_ptr[j];
                    const float br = r1[j];
                    const float bi = i1[j];
                    const float vr = br * wr - bi * wi;
                    const float vi = br * wi + bi * wr;
                    const float ur = r0[j];
                    const float ui = i0[j];
                    r0[j] = ur + vr;
                    i0[j] = ui + vi;
                    r1[j] = ur - vr;
                    i1[j] = ui - vi;
                }
            }
        }
    }

    // Runs an in-place M = N/2 unnormalised inverse complex FFT on bit-reversed SoA buffers.
    void fft_inverse_bitrev(float* __restrict re, float* __restrict im) const {
        for (int i = 0; i < half_; i += 2) {
            const float ur = re[i], ui = im[i];
            const float vr = re[i + 1], vi = im[i + 1];
            re[i] = ur + vr;
            im[i] = ui + vi;
            re[i + 1] = ur - vr;
            im[i + 1] = ui - vi;
        }
        for (int half_len = 2; half_len < half_; half_len <<= 1) {
            const int len = half_len << 1;
            const float* __restrict wr_ptr = tw_re_.data() + (half_len - 1);
            const float* __restrict wi_ptr = tw_im_.data() + (half_len - 1);
            for (int i = 0; i < half_; i += len) {
                float* __restrict r0 = re + i;
                float* __restrict i0 = im + i;
                float* __restrict r1 = r0 + half_len;
                float* __restrict i1 = i0 + half_len;
                for (int j = 0; j < half_len; ++j) {
                    const float wr = wr_ptr[j];
                    const float wi = wi_ptr[j];
                    const float br = r1[j];
                    const float bi = i1[j];
                    const float vr = br * wr + bi * wi;
                    const float vi = bi * wr - br * wi;
                    const float ur = r0[j];
                    const float ui = i0[j];
                    r0[j] = ur + vr;
                    i0[j] = ui + vi;
                    r1[j] = ur - vr;
                    i1[j] = ui - vi;
                }
            }
        }
    }

private:
    int n_;
    int half_;
    std::vector<int> rev_;
    std::vector<float> tw_re_;
    std::vector<float> tw_im_;
    std::vector<float> rtw_re_;
    std::vector<float> rtw_im_;
};

// torch's reflect padding: the edge sample is not repeated.
inline void reflect_pad_into(const float* x, int n, int left, int right, std::vector<float>& y) {
    if (left < 0 || right < 0 || n <= left || n <= right) {
        throw std::runtime_error("reflect pad larger than the signal");
    }
    y.resize(static_cast<size_t>(n) + static_cast<size_t>(left) + static_cast<size_t>(right));
    for (int i = 0; i < left; ++i) {
        y[i] = x[left - i];
    }
    std::memcpy(y.data() + left, x, static_cast<size_t>(n) * sizeof(float));
    for (int i = 0; i < right; ++i) {
        y[static_cast<size_t>(left + n + i)] = x[n - 2 - i];
    }
}

struct DemucsStftScratch {
    std::vector<float> buf_re;
    std::vector<float> buf_im;
    std::vector<float> xp;
    std::vector<float> y;
};

// Precomputed HTDemucs STFT/iSTFT plan for fixed (nfft, segment_length).
// Caches the normalised Hann periodic window and overlap-add inverse envelope once.
class DemucsStftPlan {
public:
    DemucsStftPlan(int nfft, int length)
        : fft_(nfft),
          nfft_(nfft),
          hl_(nfft / 4),
          F_(nfft / 2),
          length_(length),
          n_frames_(length > 0 ? (length + (nfft / 4) - 1) / (nfft / 4) : 0),
          pad_((nfft / 4) / 2 * 3),
          right_pad_(pad_ + n_frames_ * hl_ - length),
          le_out_(hl_ * n_frames_ + 2 * pad_),
          frames_ispec_(n_frames_ + 4),
          full_len_(n_frames_ > 0
                        ? static_cast<size_t>(nfft_) +
                              static_cast<size_t>(hl_) * static_cast<size_t>(frames_ispec_ - 1)
                        : 0) {
        if (nfft < 8 || (nfft & (nfft - 1)) != 0) {
            throw std::invalid_argument("HTDemucs nfft must be a power of two >= 8");
        }
        if (length <= 0) {
            throw std::invalid_argument("HTDemucs segment length must be positive");
        }
        if (length <= pad_ || length <= right_pad_) {
            throw std::runtime_error("reflect pad larger than the signal");
        }

        win_norm_.resize(static_cast<size_t>(nfft_));
        inv_env_.resize(static_cast<size_t>(length_));

        std::vector<double> win_d(static_cast<size_t>(nfft_));
        const double norm = 1.0 / std::sqrt(static_cast<double>(nfft_));
        for (int i = 0; i < nfft_; ++i) {
            win_d[i] = 0.5 - 0.5 * std::cos(2.0 * M_PI * i / nfft_);
            win_norm_[i] = static_cast<float>(win_d[i] * norm);
        }

        std::vector<double> env(full_len_, 0.0);
        for (int t = 0; t < frames_ispec_; ++t) {
            const size_t off = static_cast<size_t>(t) * static_cast<size_t>(hl_);
            for (int i = 0; i < nfft_; ++i) {
                env[off + i] += win_d[i] * win_d[i];
            }
        }
        for (int i = 0; i < length_; ++i) {
            const size_t j = static_cast<size_t>(nfft_ / 2 + pad_) + static_cast<size_t>(i);
            if (static_cast<int>(j - static_cast<size_t>(nfft_ / 2)) < le_out_ &&
                j < full_len_ && env[j] > 1e-11) {
                inv_env_[i] = static_cast<float>(1.0 / env[j]);
            } else {
                inv_env_[i] = 0.0f;
            }
        }
    }

    int n_frames() const { return n_frames_; }
    int freq_bins() const { return F_; }
    int length() const { return length_; }

    void init_scratch(DemucsStftScratch& s) const {
        s.buf_re.resize(static_cast<size_t>(F_));
        s.buf_im.resize(static_cast<size_t>(F_));
        s.xp.resize(static_cast<size_t>(length_) + static_cast<size_t>(pad_) + static_cast<size_t>(right_pad_));
        s.y.resize(full_len_);
    }

    // HTDemucs._spec for one channel: writes [F = nfft/2][T] f-major into separate re/im planes.
    // Drops the Nyquist bin and the two edge frames on each side, matching the model forward.
    void spec_into(const float* x, float* out_re, float* out_im, DemucsStftScratch& s) const {
        reflect_pad_into(x, length_, pad_, right_pad_, s.xp);
        s.buf_re.resize(static_cast<size_t>(F_));
        s.buf_im.resize(static_cast<size_t>(F_));

        const int M = F_;
        const int half_m = M / 2;
        const int T = n_frames_;
        const int* rev = fft_.bit_rev();
        const float* rtw_re = fft_.rtw_re();
        const float* rtw_im = fft_.rtw_im();
        const float* win = win_norm_.data();
        float* bre = s.buf_re.data();
        float* bim = s.buf_im.data();

        for (int t = 0; t < T; ++t) {
            const float* frame = s.xp.data() + static_cast<size_t>(t) * static_cast<size_t>(hl_);
            for (int k = 0; k < M; ++k) {
                const int r = rev[k];
                bre[r] = frame[2 * k]     * win[2 * k];
                bim[r] = frame[2 * k + 1] * win[2 * k + 1];
            }
            fft_.fft_forward_bitrev(bre, bim);

            out_re[t] = bre[0] + bim[0];
            out_im[t] = 0.0f;
            out_re[static_cast<size_t>(half_m) * T + t] = bre[half_m];
            out_im[static_cast<size_t>(half_m) * T + t] = -bim[half_m];

            for (int k = 1; k < half_m; ++k) {
                const int mk = M - k;
                const float ar = bre[k],  ai = bim[k];
                const float br = bre[mk], bi = -bim[mk];
                const float er = 0.5f * (ar + br);
                const float ei = 0.5f * (ai + bi);
                const float or_ = 0.5f * (ai - bi);
                const float oi  = 0.5f * (br - ar);
                const float wr = rtw_re[k], wi = rtw_im[k];
                const float tr = or_ * wr - oi * wi;
                const float ti = or_ * wi + oi * wr;
                out_re[static_cast<size_t>(k) * T + t]  = er + tr;
                out_im[static_cast<size_t>(k) * T + t]  = ei + ti;
                out_re[static_cast<size_t>(mk) * T + t] = er - tr;
                out_im[static_cast<size_t>(mk) * T + t] = ti - ei;
            }
        }
    }

    // HTDemucs._ispec for one channel: reads denormalised [F][T] (re*sd + mean, im*sd + mean)
    // and writes length_ samples to `out`. If `time_branch != nullptr`, adds (time_branch[i]*sdt + meant).
    void ispec_into(const float* in_re, const float* in_im, double sd, double mean,
                    const float* time_branch, double sdt, double meant,
                    float* out, DemucsStftScratch& s) const {
        s.buf_re.resize(static_cast<size_t>(F_));
        s.buf_im.resize(static_cast<size_t>(F_));
        s.y.assign(full_len_, 0.0f);

        const int M = F_;
        const int half_m = M / 2;
        const int T = n_frames_;
        const int* rev = fft_.bit_rev();
        const float* rtw_re = fft_.rtw_re();
        const float* rtw_im = fft_.rtw_im();
        const float* win = win_norm_.data();
        const float sd_f = static_cast<float>(sd);
        const float mean_f = static_cast<float>(mean);
        float* bre = s.buf_re.data();
        float* bim = s.buf_im.data();
        float* y = s.y.data();

        for (int st = 0; st < T; ++st) {
            // st corresponds to t = st + 2 (skipping the two zero edge frames on each side).
            const size_t off = static_cast<size_t>(st + 2) * static_cast<size_t>(hl_);

            // c2r ignores DC imag and HTDemucs zero-pads the Nyquist bin.
            const float dc = in_re[st] * sd_f + mean_f;
            bre[0] = dc;
            bim[0] = dc;

            const int r_mid = rev[half_m];
            const float hr = in_re[static_cast<size_t>(half_m) * T + st] * sd_f + mean_f;
            const float hi = in_im[static_cast<size_t>(half_m) * T + st] * sd_f + mean_f;
            bre[r_mid] = 2.0f * hr;
            bim[r_mid] = -2.0f * hi;

            for (int k = 1; k < half_m; ++k) {
                const int mk = M - k;
                const float ar = in_re[static_cast<size_t>(k) * T + st] * sd_f + mean_f;
                const float ai = in_im[static_cast<size_t>(k) * T + st] * sd_f + mean_f;
                const float br = in_re[static_cast<size_t>(mk) * T + st] * sd_f + mean_f;
                const float bi = -(in_im[static_cast<size_t>(mk) * T + st] * sd_f + mean_f);
                const float er = ar + br, ei = ai + bi;
                const float dr = ar - br, di = ai - bi;
                const float wr = rtw_re[k], wi = rtw_im[k];
                const float or_ = dr * wr + di * wi;
                const float oi  = di * wr - dr * wi;
                const int rk = rev[k];
                bre[rk] = er - oi;
                bim[rk] = ei + or_;
                const int rmk = rev[mk];
                bre[rmk] = er + oi;
                bim[rmk] = or_ - ei;
            }

            fft_.fft_inverse_bitrev(bre, bim);

            float* y_off = y + off;
            for (int k = 0; k < M; ++k) {
                y_off[2 * k]     += bre[k] * win[2 * k];
                y_off[2 * k + 1] += bim[k] * win[2 * k + 1];
            }
        }

        // center=True drops nfft/2 at the start; then HTDemucs crops `pad` more.
        const size_t crop_start = static_cast<size_t>(nfft_ / 2 + pad_);
        const float* inv_env = inv_env_.data();
        if (time_branch != nullptr) {
            for (int i = 0; i < length_; ++i) {
                const size_t j = crop_start + static_cast<size_t>(i);
                const float y_val = (j < full_len_) ? y[j] * inv_env[i] : 0.0f;
                out[i] = static_cast<float>(static_cast<double>(time_branch[i]) * sdt + meant) + y_val;
            }
        } else {
            for (int i = 0; i < length_; ++i) {
                const size_t j = crop_start + static_cast<size_t>(i);
                out[i] = (j < full_len_) ? y[j] * inv_env[i] : 0.0f;
            }
        }
    }

private:
    RealFFT fft_;
    int nfft_;
    int hl_;
    int F_;
    int length_;
    int n_frames_;
    int pad_;
    int right_pad_;
    int le_out_;
    int frames_ispec_;
    size_t full_len_;
    std::vector<float> win_norm_;
    std::vector<float> inv_env_;
};

} // namespace st
