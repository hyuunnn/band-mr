#!/usr/bin/env python3
"""SCNet-Roformer(MUSDB18HQ + MoisesDB) → 복소수 없는 ONNX(fp32) 변환 + 검증.

사용법: python export_scnet_roformer_onnx.py <출력폴더>

DemucsSeparator와 같은 입출력: audio [1,2,262144] → stems [1,4,2,262144]
(drums, bass, other, vocals). 모델 원래 출력 순서(vocals, bass, drums, other)는
그래프 끝에서 앱 순서로 바꾼다. 가중치는 8초 학습이지만 온디바이스는 6초 청크.

우회:
- torch.stft(center=False, Hann(N+1) 창, 나이퀴스트 제외) → conv1d DFT re/im 쌍.
- FeatureConversion의 rfft/irfft+complex → 직교 정규화 DFT 행렬곱(T 상수).
- 복소 마스크 곱·irfft·fold → 실수 곱·DFT 행렬곱·블록 중첩합.
"""
import hashlib
import math
import os
import subprocess
import sys
import time
import urllib.request

import numpy as np
import torch as th
import torch.nn.functional as F

USAGE = "사용법: python export_scnet_roformer_onnx.py <출력폴더>"
if len(sys.argv) != 2:
    print(USAGE, file=sys.stderr)
    sys.exit(2)
OUT_DIR = sys.argv[1]
os.makedirs(OUT_DIR, exist_ok=True)

MSS_REPO = "https://github.com/ZFTurbo/Music-Source-Separation-Training.git"
SEG = 262_144
ZF = "https://github.com/ZFTurbo/Music-Source-Separation-Training/releases/download"
NAME = "scnet_roformer_fp16_musdb_moises_sdr_9.3759"
CKPT_URL = f"{ZF}/v1.0.24/{NAME}.ckpt"
CONFIG_URL = f"{ZF}/v1.0.24/{NAME}.yaml"
FNAME = "scnet-roformer-fp32.onnx"
APP_ORDER = ["drums", "bass", "other", "vocals"]


def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def download(url, dest):
    if os.path.exists(dest) and os.path.getsize(dest) > 0:
        log(f"이미 있음: {dest}")
        return
    log(f"다운로드: {url}")
    urllib.request.urlretrieve(url, dest)


def rel_err(a, b):
    return ((a - b).norm() / a.norm()).item()


def stft_pair(model, x, frames):
    """SCNetRoformer.stft와 수치 동등. x [B,C,L] → (re, im) [B,C,N/2,frames]."""
    b, c, length = x.shape
    nfft, hop = model.nfft, model.hop_length
    pad_left = nfft - hop
    pad_right = (frames - 1) * hop + nfft - pad_left - length
    x = F.pad(x, (pad_left, pad_right)).reshape(b * c, 1, -1)
    k = nfft // 2
    ang = (2.0 * math.pi / nfft) * th.outer(th.arange(k, dtype=th.float32), th.arange(nfft, dtype=th.float32))
    win = model.window[None, :]
    weight = th.cat([th.cos(ang) * win, -th.sin(ang) * win], dim=0).unsqueeze(1)
    proj = F.conv1d(x, weight, stride=hop)
    return proj[:, :k].reshape(b, c, k, frames), proj[:, k:].reshape(b, c, k, frames)


def istft_pair(model, re, im, length):
    """SCNetRoformer.istft와 수치 동등. re/im [B,S,C,N/2,T] → [B,S,C,length].

    나이퀴스트 빈은 원본도 0으로 채우므로 행렬에서 뺀다. DC 허수부는 sin(0)=0으로 무시된다.
    """
    *lead, k, frames = re.shape
    nfft, hop = model.nfft, model.hop_length
    assert k == nfft // 2 and nfft % hop == 0
    ang = (2.0 * math.pi / nfft) * th.outer(th.arange(k, dtype=th.float32), th.arange(nfft, dtype=th.float32))
    wgt = th.full((k, 1), 2.0)
    wgt[0] = 1.0
    win = model.window[None, :]
    cos_m = th.cos(ang) * wgt / nfft * win
    sin_m = th.sin(ang) * wgt / nfft * win
    re = re.reshape(-1, k, frames).transpose(1, 2)
    im = im.reshape(-1, k, frames).transpose(1, 2)
    seg = (re @ cos_m) - (im @ sin_m)  # [B', T, N]

    nblk = nfft // hop
    blocks = seg.reshape(seg.shape[0], frames, nblk, hop)
    y = sum(F.pad(blocks[:, :, j], (0, 0, j, nblk - 1 - j)) for j in range(nblk))
    y = y.reshape(seg.shape[0], -1)

    w2 = (model.window ** 2).reshape(nblk, hop)
    env = sum(F.pad(w2[j].expand(frames, hop), (0, 0, j, nblk - 1 - j)) for j in range(nblk)).reshape(-1)
    pad_left = nfft - hop
    y = y[:, pad_left:pad_left + length] / env[pad_left:pad_left + length]
    return y.reshape(*lead, length)


def rfft_ortho(x, n):
    """torch.fft.rfft(x, dim=3, norm='ortho')의 실수 쌍. 마지막 축 길이 n은 상수."""
    tv = th.arange(n, dtype=x.dtype)
    kv = th.arange(n // 2 + 1, dtype=x.dtype)
    ang = (2.0 * math.pi / n) * th.outer(kv, tv)
    scale = n ** -0.5
    return F.linear(x, th.cos(ang) * scale), F.linear(x, -th.sin(ang) * scale)


def irfft_ortho(re, im, n):
    """torch.fft.irfft(..., dim=3, norm='ortho')의 실수 쌍."""
    k = n // 2 + 1
    tv = th.arange(n, dtype=re.dtype)
    kv = th.arange(k, dtype=re.dtype)
    ang = (2.0 * math.pi / n) * th.outer(tv, kv)
    w = th.ones(k, dtype=re.dtype)
    w[1:-1] = 2.0
    w = w * (n ** -0.5)
    return re @ (th.cos(ang) * w).t() - im @ (th.sin(ang) * w).t()


def frame_count(model, length):
    frames = math.ceil(length / model.hop_length) + model.nfft // model.hop_length - 1
    return frames + frames % 2


def patch_feature_conversion(FeatureConversion, n_time):
    """T 길이를 상수로 고정한다(트레이스에서 shape 연산이 남지 않게)."""

    def forward(self, x):
        x = x.float()
        if self.inverse:
            half = self.channels // 2
            return irfft_ortho(x[:, :half], x[:, half:], n_time)
        re, im = rfft_ortho(x, n_time)
        return th.cat([re, im], dim=1)

    FeatureConversion.forward = forward


def patched_forward(model, x):
    b, c, length = x.shape
    frames = frame_count(model, length)
    s_re, s_im = stft_pair(model, x, frames)
    z = th.stack([s_re, s_im], dim=2).reshape(b, c * 2, s_re.shape[2], frames)
    z = model.first_conv(z)
    skips, lens, origs = [], [], []
    for sd in model.encoder:
        z, skip, lengths, original = sd(z)
        skips.append(skip)
        lens.append(lengths)
        origs.append(original)
    z = model.separation_net(z)
    masks = []
    for source in model.sources:
        y = z
        for level, (fusion, su) in enumerate(model.decoders[source]):
            depth = len(skips) - 1 - level
            y = su(fusion(y, skips[depth]), lens[depth], origs[depth])
        masks.append(F.glu(y, dim=1))
    m = th.stack(masks, dim=1)
    m = m.view(b, len(model.sources), c, 2, *m.shape[-2:])
    m_re, m_im = m[:, :, :, 0], m[:, :, :, 1]
    sr, si = s_re.unsqueeze(1), s_im.unsqueeze(1)
    return istft_pair(model, sr * m_re - si * m_im, sr * m_im + si * m_re, length)


class AppOrder(th.nn.Module):
    def __init__(self, model):
        super().__init__()
        self.model = model
        self.order = [model.sources.index(s) for s in APP_ORDER]

    def forward(self, x):
        y = patched_forward(self.model, x)
        return th.stack([y[:, i] for i in self.order], dim=1)


def ensure_mss(cache):
    dest = os.path.join(cache, "Music-Source-Separation-Training")
    if not os.path.isdir(os.path.join(dest, "models", "scnet_roformer")):
        log("ZFTurbo 레포 클론")
        subprocess.check_call(["git", "clone", "--depth", "1", MSS_REPO, dest])
    return dest


def unwrap_state(raw):
    if isinstance(raw, dict):
        for key in ("state_dict", "model", "model_state_dict"):
            if key in raw and isinstance(raw[key], dict):
                raw = raw[key]
                break
    out = {}
    for k, v in raw.items():
        nk = k
        for prefix in ("model.", "net.", "module."):
            if nk.startswith(prefix):
                nk = nk[len(prefix):]
        out[nk] = v.float() if th.is_floating_point(v) else v
    return out


log("캐시·의존 준비")
cache = os.path.join(OUT_DIR, "_cache")
os.makedirs(cache, exist_ok=True)
mss = ensure_mss(cache)
sys.path.insert(0, mss)

import yaml  # noqa: E402
from models.scnet_roformer.scnet_roformer import FeatureConversion, SCNetRoformer  # noqa: E402

cfg_path = os.path.join(cache, f"{NAME}.yaml")
ckpt_path = os.path.join(cache, f"{NAME}.ckpt")
download(CONFIG_URL, cfg_path)
download(CKPT_URL, ckpt_path)

with open(cfg_path) as f:
    # 공식 yaml에 !!python/tuple이 있어 SafeLoader는 실패한다
    mc = yaml.load(f, Loader=yaml.FullLoader)["model"]
log(f"모델 생성: sources={mc['sources']} dims={mc['dims']} nfft={mc['nfft']} hop={mc['hop_size']}")
model = SCNetRoformer(**mc).cpu().eval()
state = unwrap_state(th.load(ckpt_path, map_location="cpu", weights_only=False))
missing, unexpected = model.load_state_dict(state, strict=False)
log(f"가중치 로드: 누락 {len(missing)} 여분 {len(unexpected)}")
assert not missing and not unexpected, (missing[:6], unexpected[:6])
assert sorted(model.sources) == sorted(APP_ORDER), model.sources

log("STFT/iSTFT/FFT 패치 수치 대조")
with th.no_grad():
    x_ref = th.randn(1, 2, 44_100) * 0.1
    fr = frame_count(model, x_ref.shape[-1])
    spec = model.stft(x_ref, fr)
    s_re, s_im = stft_pair(model, x_ref, fr)
    stft_rel = max(rel_err(spec.real, s_re), rel_err(spec.imag, s_im))
    m = th.randn(1, 4, 2, *spec.shape[-2:], dtype=th.complex64)
    y_ref = model.istft(spec.unsqueeze(1) * m, x_ref.shape[-1])
    p = spec.unsqueeze(1) * m
    istft_rel = rel_err(y_ref, istft_pair(model, p.real, p.imag, x_ref.shape[-1]))
    t_fft = th.randn(2, 8, 16, 32)
    ref = th.fft.rfft(t_fft, dim=3, norm="ortho")
    re, im = rfft_ortho(t_fft, 32)
    rfft_rel = rel_err(ref.real, re)
    irfft_rel = rel_err(t_fft, irfft_ortho(re, im, 32))
log(f"stft rel={stft_rel:.2e} istft rel={istft_rel:.2e} rfft rel={rfft_rel:.2e} irfft rel={irfft_rel:.2e}")
# 4096pt 직접 DFT는 float32에서 ~1e-4. 가청 오차보다 작고 ONNX 대조가 본검증이다
assert stft_rel < 1e-3 and istft_rel < 1e-3, "STFT 패치가 원본과 다름"
assert rfft_rel < 1e-5 and irfft_rel < 1e-5

log("원본(complex) 대비 패치 경로 (짧은 클립)")
with th.no_grad():
    y_ref = model(x_ref)
    assert y_ref.shape == (1, 4, 2, 44_100), y_ref.shape
    original_fc = FeatureConversion.forward
    patch_feature_conversion(FeatureConversion, fr)
    y_new = patched_forward(model, x_ref)
rel = rel_err(y_ref, y_new)
log(f"패치 검증: rel_err={rel:.2e}, max_abs_diff={(y_ref - y_new).abs().max().item():.2e}")
assert rel < 5e-3, "패치된 경로가 원본과 다름"

log("export 길이 원본 기준 출력")
rng = np.random.RandomState(42)
base = rng.randn(1, 2, SEG - 44_100).astype(np.float32) * 0.1
xt = np.zeros((1, 2, SEG), dtype=np.float32)
xt[:, :, : base.shape[2]] = base
active = base.shape[2]
FeatureConversion.forward = original_fc
with th.no_grad():
    y_full = model(th.from_numpy(xt))
order = [model.sources.index(s) for s in APP_ORDER]
y_pt = th.stack([y_full[:, i] for i in order], dim=1).numpy()
del y_full

n_time = frame_count(model, SEG)
log(f"export용 STFT 프레임: {n_time}")
patch_feature_conversion(FeatureConversion, n_time)
wrapper = AppOrder(model).eval()

dest = os.path.join(OUT_DIR, FNAME)
tmp = os.path.join(OUT_DIR, f"tmp-{FNAME}")
if os.path.exists(dest):
    log(f"{FNAME} 이미 있음 — export 건너뜀")
else:
    log(f"export 시작: {FNAME} (seg={SEG}, opset=18)")
    t0 = time.time()
    with th.no_grad():
        th.onnx.export(
            wrapper,
            th.randn(1, 2, SEG),
            tmp,
            opset_version=18,
            input_names=["audio"],
            output_names=["stems"],
            dynamo=False,
            do_constant_folding=False,
        )
    log(f"export 완료 ({time.time() - t0:.0f}s): {os.path.getsize(tmp) / 1e6:.0f}MB")
    os.replace(tmp, dest)

log("검증")
import onnxruntime as ort  # noqa: E402

opts = ort.SessionOptions()
opts.intra_op_num_threads = 4
sess = ort.InferenceSession(dest, opts, providers=["CPUExecutionProvider"])
inp = sess.get_inputs()[0]
assert list(inp.shape) == [1, 2, SEG], inp.shape
t0 = time.time()
y_ort = sess.run(None, {"audio": xt})[0]
log(f"ORT 추론 1회: {time.time() - t0:.2f}s")
assert y_ort.shape == (1, 4, 2, SEG), y_ort.shape
assert np.isfinite(y_ort).all()
pa = y_pt[..., :active].ravel()
oa = y_ort[..., :active].ravel()
corr = np.corrcoef(pa, oa)[0, 1]
rms = float(np.sqrt(((pa - oa) ** 2).mean()) / np.sqrt((pa ** 2).mean()))
log(f"원본 PyTorch 대비 활성구간 corr={corr:.4f} relRMS={rms:.4f}")
assert corr > 0.99, "원본과 차이"
assert rms < 0.1, "오차 큼"

digest = sha256(dest)
log(f"해시: {FNAME} size={os.path.getsize(dest) / 1e6:.0f}MB sha256={digest}")
log("ALL_OK")
log(f"ModelCatalog.kt sha256 핀: {digest}")
log(f"approxSizeMb: {int(round(os.path.getsize(dest) / 1e6))}")
