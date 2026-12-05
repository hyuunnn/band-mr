"""AI OFF 제거 체인(SpectralStage·DspChain)의 numpy 기준 구현과 평가 도구.

앱의 Kotlin 구현은 이 계산을 그대로 따른다(같은 입력에서 PCM16 ±1 LSB 이내). 파라미터를 바꿀 때는
여기서 먼저 바꿔 MUSDB18 발췌로 채점하고, Kotlin 테이블과 테스트 기준값을 함께 갱신한다.

    python3 tools/ai_off_dsp_reference.py fingerprint            # DspChainReferenceTest 기준값
    python3 tools/ai_off_dsp_reference.py eval <MUSDB18-7 폴더>   # 스템별 감쇠·보존 지표

스트림 규약: 입력 앞에 N-HOP개의 0을 둔 것으로 보고 프레임 k = 스트림[k·HOP-(N-HOP), k·HOP+HOP).
프레임 c의 마스크는 c-ht..c+ht(시간 중간값)와 c-1..c+1(통계 평활)을 본다. 스트림 밖 프레임은 0.
출력은 입력과 같은 인덱스로 정렬된다(지연 보상은 앱의 재생기·내보내기가 한다).
"""
import glob
import os
import subprocess
import sys
from concurrent.futures import ProcessPoolExecutor

import numpy as np

SR, N, HOP = 44100, 4096, 1024
BINS = N // 2 + 1
LOOKAHEAD = 12
VOCAL, DRUMS, BASS, GUITAR = 1, 2, 4, 8
EPS = np.float32(1e-20)

FREQ = np.maximum(np.arange(BINS, dtype=np.float64) * SR / N, 1e-3)
LOGF = np.log2(FREQ)


def lerp_log(points):
    """[(Hz, 값), …]을 로그 주파수축에서 선형 보간한다(양끝 바깥은 끝값)."""
    return np.interp(LOGF, np.log2([p[0] for p in points]), [p[1] for p in points])


def smoothstep(x, lo, hi):
    t = np.clip((x - lo) / (hi - lo), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


HALF_T = np.rint(lerp_log([(250.0, 12.0), (500.0, 4.0)])).astype(int)        # 시간 중간값 반폭(프레임)
HALF_F = np.rint(lerp_log([(150.0, 3.0), (800.0, 15.0)])).astype(int)        # 주파수 중간값 반폭(빈)
DRUM_BETA2 = (lerp_log([(100.0, 1.4), (180.0, 0.8), (500.0, 0.5), (1500.0, 0.4), (3000.0, 0.5), (6000.0, 1.2)]) ** 2).astype(np.float32)
BASS_BETA2 = (lerp_log([(120.0, 0.6), (250.0, 1.0)]) ** 2).astype(np.float32)
BASS_BAND = (1.0 - smoothstep(LOGF - np.log2(200.0), -0.5, 0.5)).astype(np.float32)
VOCAL_BAND = smoothstep(LOGF - np.log2(250.0), -0.75, 0.75).astype(np.float32)
GUITAR_BAND = (smoothstep(LOGF - np.log2(150.0), -0.25, 0.25)
               * (1.0 - smoothstep(LOGF - np.log2(8000.0), -0.25, 0.25))).astype(np.float32)
GUITAR_BETA2 = np.float32(0.36)
GUITAR_SIM_LO, GUITAR_SIM_HI = np.float32(0.75), np.float32(0.98)
VOCAL_THR_SOFT, VOCAL_THR_HARD = 0.6, -0.4
VOCAL_DEPTH_SOFT_DB, VOCAL_DEPTH_HARD_DB = 12.0, 40.0
STAT_HALF_F = 2
WINDOW = np.sqrt(0.5 - 0.5 * np.cos(2.0 * np.pi * np.arange(N) / N)).astype(np.float32)


def analyze(x):
    """x: [T, C] float32 → 복소 스펙트럼 [F, BINS, C]. F는 출력 T개에 필요한 프레임 수(뒤는 0 입력)."""
    frames = int(np.ceil(x.shape[0] / HOP)) + 3 + LOOKAHEAD
    padded = np.zeros(((frames - 1) * HOP + N, x.shape[1]), np.float32)
    padded[N - HOP:N - HOP + x.shape[0]] = x
    idx = np.arange(N)[None, :] + HOP * np.arange(frames)[:, None]
    return np.fft.rfft((padded[idx] * WINDOW[None, :, None]).astype(np.float64), axis=1)


def synthesize(spec, length):
    fr = np.fft.irfft(spec, n=N, axis=1) * WINDOW[None, :, None].astype(np.float64)
    y = np.zeros(((spec.shape[0] - 1) * HOP + N, spec.shape[2]))
    for i in range(spec.shape[0]):
        y[i * HOP:i * HOP + N] += fr[i]
    return (0.5 * y[N - HOP:N - HOP + length]).astype(np.float32)


def median_time(mag):
    """빈마다 반폭 HALF_T[j]의 중앙 정렬 시간 중간값. 스트림 밖 프레임은 0."""
    out = np.empty_like(mag)
    for h in np.unique(HALF_T):
        j = np.where(HALF_T == h)[0]
        pad = np.zeros((mag.shape[0] + 2 * h, len(j)), mag.dtype)
        pad[h:h + mag.shape[0]] = mag[:, j]
        win = np.lib.stride_tricks.sliding_window_view(pad, 2 * h + 1, axis=0)
        out[:, j] = np.sort(win, axis=2)[:, :, h]
    return out


def median_freq(mag):
    """프레임마다 반폭 HALF_F[j]의 주파수 중간값. 가장자리는 있는 빈만(정렬 후 cnt//2번째)."""
    out = np.empty_like(mag)
    for h in np.unique(HALF_F):
        j = np.where(HALF_F == h)[0]
        idx = j[:, None] + np.arange(-h, h + 1)[None, :]
        valid = (idx >= 0) & (idx < BINS)
        vals = np.where(valid[None], mag[:, np.clip(idx, 0, BINS - 1)], np.inf)
        pick = (valid.sum(1) // 2)[None, :, None]
        out[:, j] = np.take_along_axis(np.sort(vals, axis=2), pick, axis=2)[:, :, 0]
    return out


def box_freq(a, h=STAT_HALF_F):
    # 누적합의 차로 구하면 float32에서 고역의 작은 값이 저역의 큰 합에 묻힌다 → 항을 직접 더한다
    p = np.pad(a, ((0, 0), (h, h)), mode='constant')
    out = np.zeros_like(a)
    for d in range(2 * h + 1):
        out += p[:, d:d + a.shape[1]]
    return out


def box_time3(a):
    p = np.pad(a, ((1, 1), (0, 0)), mode='constant')
    return p[:-2] + p[1:-1] + p[2:]


def gains(spec, mask, strength=1.0):
    """spec: [F, BINS, C] 복소 → 실수 게인 [F, BINS] (좌우 공통)"""
    stereo = spec.shape[2] == 2
    if stereo:
        left, right = spec[..., 0], spec[..., 1]
        pl = (left.real ** 2 + left.imag ** 2).astype(np.float32)
        pr = (right.real ** 2 + right.imag ** 2).astype(np.float32)
        mag = np.sqrt(pl + pr)
    else:
        mag = np.abs(spec[..., 0]).astype(np.float32)
    vocal = stereo and mask & VOCAL
    guitar = stereo and mask & GUITAR
    g = np.ones(mag.shape, np.float32)
    if mask & (DRUMS | BASS) or guitar:
        h2 = median_time(mag) ** 2
        p2 = median_freq(mag) ** 2
    if vocal or guitar:
        cr = (left.real * right.real + left.imag * right.imag).astype(np.float32)
        spl, spr, scr = (box_time3(box_freq(a)) for a in (pl, pr, cr))
        sim = 2.0 * scr / (spl + spr + EPS)
    if mask & DRUMS:
        g *= (h2 + EPS) / (h2 + DRUM_BETA2[None, :] * p2 + EPS)
    if mask & BASS:
        g *= 1.0 - BASS_BAND[None, :] * h2 / (h2 + BASS_BETA2[None, :] * p2 + EPS)
    if guitar:
        u = np.clip((sim - GUITAR_SIM_LO) / (GUITAR_SIM_HI - GUITAR_SIM_LO), 0.0, 1.0)
        g *= 1.0 - (1.0 - u * u * (3.0 - 2.0 * u)) * (h2 / (h2 + GUITAR_BETA2 * p2 + EPS)) * GUITAR_BAND[None, :]
    if vocal:
        s = min(max(float(strength), 0.0), 1.0)
        thr = np.float32(VOCAL_THR_SOFT + (VOCAL_THR_HARD - VOCAL_THR_SOFT) * s)
        depth = VOCAL_DEPTH_SOFT_DB + (VOCAL_DEPTH_HARD_DB - VOCAL_DEPTH_SOFT_DB) * s
        t = np.clip((sim - thr) / (np.float32(1.0) - thr), 0.0, 1.0)
        g *= 1.0 - np.float32(1.0 - 10.0 ** (-depth / 20.0)) * t * t * VOCAL_BAND[None, :]
    return g.astype(np.float32)


def active(mask, channels):
    return bool(mask & (DRUMS | BASS)) or (channels == 2 and bool(mask & (VOCAL | GUITAR)))


def process(x, mask, strength=1.0):
    """x: [T, C] float32(-1..1) → 같은 길이·같은 정렬의 처리 결과."""
    if not active(mask, x.shape[1]):
        return x.copy()
    spec = analyze(x)
    return synthesize(spec * gains(spec, mask, strength)[..., None], x.shape[0])


# ---------- DspChainReferenceTest 기준값 ----------

FINGERPRINT_FRAMES = 60_000


def test_signal():
    """Kotlin 테스트의 testSignal()과 같은 정수식(두 언어에서 비트가 같다)."""
    def tri(f, period):
        p, half = f % period, period // 2
        return np.where(p < half, p * 2 - half, (period - p) * 2 - half)

    f = np.arange(FINGERPRINT_FRAMES, dtype=np.int64)
    seed, noise = 20261206, np.empty(FINGERPRINT_FRAMES, np.int64)
    for i in range(FINGERPRINT_FRAMES):
        seed = (seed * 1103515245 + 12345) & 0xFFFFFFFF
        noise[i] = ((seed >> 16) & 0x7FFF) - 16384
    common = tri(f, 100) * 60 + tri(f, 735) * 16 + np.where(f % 11025 < 96, noise >> 2, 0)
    side = tri(f, 29) * 180
    return np.stack([common + side, common - side], 1).astype(np.int16)


def fingerprint():
    x = test_signal().astype(np.float32) / np.float32(32768.0)
    for name, mask, strength in (('VOCAL', 1, 1.0), ('VOCAL_SOFT', 1, 0.3), ('DRUMS', 2, 1.0),
                                 ('BASS', 4, 1.0), ('GUITAR', 8, 1.0), ('ALL', 15, 1.0)):
        y = (np.clip(process(x, mask, strength), -1.0, 0.9999) * 32767.0).astype(np.int32)
        rms = np.sqrt((y.reshape(6, -1, 2).astype(np.float64) ** 2).mean(1)).ravel()
        print(f'        Case("{name}", {mask}, {strength}f, doubleArrayOf(' + ', '.join(f'{v:.2f}' for v in rms) + ')),')


# ---------- MUSDB18 발췌 평가 ----------

STEMS = (('보컬', 4, VOCAL), ('드럼', 1, DRUMS), ('베이스', 2, BASS), ('기타(other)', 3, GUITAR))  # (이름, mp4 스트림, 마스크)
EDGE = SR // 4


def decode(path):
    """NI Stems(mp4)의 스트림 1~4(drums, bass, other, vocals)를 메모리로 푼다 → {스트림 번호: [T, 2]}"""
    out = {}
    for stream in range(1, 5):
        raw = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-map', f'0:{stream}', '-ar', str(SR), '-ac', '2',
                              '-f', 's16le', '-'], stdout=subprocess.PIPE, check=True).stdout
        out[stream] = np.frombuffer(raw, dtype='<i2').reshape(-1, 2).astype(np.float32) / 32768.0
    length = min(len(v) for v in out.values())
    return {k: v[:length] for k, v in out.items()}


def k_weight(x):
    """ITU-R BS.1770 K-가중(44.1kHz). 귀에 덜 들리는 초저역의 비중을 낮춘다."""
    from scipy.signal import lfilter
    k = np.tan(np.pi * 1681.974450955533 / SR)
    vh = 10 ** (3.999843853973347 / 20.0)
    vb, q = vh ** 0.4996667741545416, 0.7071752369554196
    a0 = 1.0 + k / q + k * k
    x = lfilter([(vh + vb * k / q + k * k) / a0, 2.0 * (k * k - vh) / a0, (vh - vb * k / q + k * k) / a0],
                [1.0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0], x, axis=0)
    k, q = np.tan(np.pi * 38.13547087602444 / SR), 0.5003270373238773
    a0 = 1.0 + k / q + k * k
    return lfilter([1.0, -2.0, 1.0], [1.0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0], x, axis=0)


def db(num, den):
    return 10 * np.log10((np.sum(num.astype(np.float64) ** 2) + 1e-10) / (np.sum(den.astype(np.float64) ** 2) + 1e-10))


def score(path):
    """한 곡에서 스템별 (기준선 대비 반주 SDR 이득, 타깃 잔류량, 나머지 보존 SDR) — K-가중.
    마스크는 믹스에서 구하고 스템마다 따로 적용해, 덜 지운 타깃과 망가뜨린 반주를 나눠 잰다."""
    stems = decode(path)
    mix = sum(stems.values())
    spec = {k: analyze(v) for k, v in stems.items()}
    mix_spec = sum(spec.values())
    out = {}
    for name, stream, mask in STEMS:
        target = k_weight(stems[stream])[EDGE:-EDGE]
        if 10 * np.log10(np.mean(stems[stream][EDGE:-EDGE] ** 2) + 1e-12) < -45.0:
            continue  # 타깃이 사실상 없는 곡은 감쇠량을 정의할 수 없다
        g = gains(mix_spec, mask)[..., None]
        rest = k_weight(mix - stems[stream])[EDGE:-EDGE]
        kept_target = k_weight(synthesize(spec[stream] * g, len(mix)))[EDGE:-EDGE]
        kept_rest = k_weight(synthesize((mix_spec - spec[stream]) * g, len(mix)))[EDGE:-EDGE]
        gain = db(rest, rest - kept_rest - kept_target) - db(rest, target)
        out[name] = (gain, db(kept_target, target), db(rest, rest - kept_rest))
    return os.path.basename(os.path.dirname(path)), out


def evaluate(root):
    files = sorted(glob.glob(os.path.join(root, '*', '*.stem.mp4')))
    if not files:
        sys.exit(f'{root} 아래에 train/·test/ 폴더의 *.stem.mp4가 없습니다')
    with ProcessPoolExecutor() as pool:
        results = list(pool.map(score, files, chunksize=2))
    print('K-가중 중앙값: 이득 = 아무것도 안 했을 때보다 좋아진 반주 SDR, 잔류 = 지운 스템이 남은 양, 보존 = 나머지의 SDR')
    for split in sorted({s for s, _ in results}):
        for name, _, _ in STEMS:
            rows = np.array([r[name] for s, r in results if s == split and name in r])
            med = np.median(rows, 0)
            print(f'{split:6s} {name:12s} n={len(rows):3d}  이득 {med[0]:+5.2f} dB  잔류 {med[1]:6.2f} dB  보존 {med[2]:5.2f} dB')


if __name__ == '__main__':
    if len(sys.argv) == 2 and sys.argv[1] == 'fingerprint':
        fingerprint()
    elif len(sys.argv) == 3 and sys.argv[1] == 'eval':
        evaluate(sys.argv[2])
    else:
        sys.exit(__doc__)
