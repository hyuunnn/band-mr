#!/usr/bin/env python3
"""ChordMini BTC (2026) / BTC-ISMIR19 -> ONNX(fp32) 변환 + 검증.

사용법:
  python export_btc_onnx.py <출력폴더> --ckpt <체크포인트 경로> --btc-dir <BTC-ISMIR19 경로> [--out-name chordmini_btc_170.onnx]

원본 저장소:
- ChordMini (2026): https://github.com/ptnghia-j/ChordMini (MIT 코드, checkpoints/btc_model_best.pth)
- BTC-ISMIR19 (2019): https://github.com/jayg996/BTC-ISMIR19 (MIT 코드, test/btc_model_large_voca.pt)
대상 어휘: 170클래스 (12루트 × 14코드 퀄리티 + X + N)

변환 설계:
- 입력: 22,050 Hz 모노 오디오 고정 길이 [1, 220500] (10초 청크)
- 전처리 내장: multi-octave CQT (n_bins=144, bins_per_octave=24, hop_length=2048,
  fmin=C1) -> log(|CQT| + 1e-6) -> (x - mean) / std
  librosa.cqt의 복소 STFT/FFT 대신 실수 Conv1d(re/im 분리) + Kaiser 저역통과 데시메이션으로
  구현해 복소수 연산 없이 opset 18 fp32 단일 ONNX 파일로 만든다.
- 출력: [1, 108, 170] 프레임별 원시 로짓(float32). 미사용 LSTM 및 옵티마이저 상태는 제외한다.
- 검증: librosa.cqt + 원본 PyTorch BTC 모델 출력과 실제 오디오에서 로짓 상관계수 및
  프레임 코드 일치율을 검증해 ALL_OK를 출력한다.
"""
import argparse
import hashlib
import math
import os
import sys
import time

import librosa
import numpy as np
import onnx
import onnxruntime as ort
import scipy.signal
import torch as th
import torch.nn as nn
import torch.nn.functional as F

SR = 22050
CHUNK_SAMPLES = 220500  # 10.0s @ 22,050 Hz
HOP_LENGTH = 2048
N_BINS = 144
BINS_PER_OCTAVE = 24
NUM_OCTAVES = N_BINS // BINS_PER_OCTAVE  # 6
TIMESTEP = 108  # floor(220500 / 2048) + 1
NUM_CHORDS = 170
DECIM_TAPS = 63  # 홀수 길이 선형 위상 Kaiser 저역통과 필터 (군지연 정확히 (TAPS-1)/2 = 31)


def log(msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class RealMultiOctaveCqt(nn.Module):
    """librosa.cqt(sr=22050, n_bins=144, bins_per_octave=24, hop_length=2048, scale=True) 실수 등가 구현."""

    def __init__(self) -> None:
        super().__init__()
        fmin = float(librosa.note_to_hz("C1"))
        freqs = librosa.cqt_frequencies(N_BINS, fmin=fmin, bins_per_octave=BINS_PER_OCTAVE)
        top_freqs = freqs[-BINS_PER_OCTAVE:]

        # 최상위 옥타브(C6..B6) 복소 필터뱅크 (24, n_fft)
        basis, lengths = librosa.filters.wavelet(
            freqs=top_freqs,
            sr=SR,
            window="hann",
            filter_scale=1.0,
            pad_fft=True,
            norm=1,
        )
        n_fft = basis.shape[1]
        self.n_fft = n_fft
        # librosa.cqt는 scale=True일 때 각 빈을 sqrt(length)로 스케일하고,
        # 필터뱅크는 STFT/FFT 상관(conjugate inner product)이므로 실수/허수 커널을 분리한다.
        # Conv1d는 상관 연산(flip 없음)이므로 conjugate를 그대로 적용:
        #   Re(sum x * conj(b)) = sum x * Re(b)
        #   Im(sum x * conj(b)) = sum x * (-Im(b))
        # 또한 librosa의 wavelet basis는 L1-norm 후 lengths / n_fft 보정이 적용되어 있으며,
        # librosa.cqt 내부 __cqt_response는 (fft_basis @ stft)로 계산하므로 시간영역 basis에
        # lengths * sqrt(1/lengths) = sqrt(lengths)가 곱해진다.
        # 정확히 맞추기 위해 librosa.filters.wavelet의 정규화 계수를 그대로 반영한다.
        scale_vec = np.sqrt(lengths)[:, None]  # scale=True -> * (lengths / sqrt(lengths)) = sqrt(lengths)
        # librosa.cqt의 __vqt_filter_fft는 basis *= lengths[:, None] / n_fft 후 rfft -> time-domain correlation은
        # sum_n x[n] * conj(basis[k, n]) * (lengths[k] / n_fft) * n_fft = sum_n x[n] * conj(basis[k, n]) * lengths[k]
        # 그리고 마지막에 scale=True이면 / sqrt(lengths[k]) -> 총합 * sqrt(lengths[k])!
        scaled_basis = basis * scale_vec
        w_re = np.real(scaled_basis).astype(np.float32)  # [24, n_fft]
        w_im = (-np.imag(scaled_basis)).astype(np.float32)  # [24, n_fft]
        kernel = np.concatenate([w_re, w_im], axis=0)[:, None, :]  # [48, 1, n_fft]
        self.register_buffer("cqt_kernel", th.from_numpy(kernel))

        # 2배 다운샘플링용 선형위상 Kaiser 저역통과 필터 (cutoff = 0.45 * Nyquist_new = 0.45, beta = 8.5)
        # librosa.resample(..., scale=True)와 동일하게 에너지 보존을 위해 sqrt(2) 배율 적용
        fir = scipy.signal.firwin(DECIM_TAPS, cutoff=0.45, window=("kaiser", 8.5)).astype(np.float32)
        fir *= math.sqrt(2.0)
        self.register_buffer("decim_kernel", th.from_numpy(fir[None, None, :]))

        # 옥타브별 추가 스케일: librosa.cqt는 옥타브 k(0=최상위..5=최하위)에서
        # filter length가 2^k배이지만 decimation 시 sqrt(2)^k가 이미 들어갔으므로
        # scale=True에서 최종 cqt /= sqrt(lengths_global)와 정확히 상쇄된다.
        # (lengths_oct_k = lengths_top * 2^k -> sqrt(2^k) / sqrt(2^k) = 1.0!)

    def forward(self, audio: th.Tensor) -> th.Tensor:
        """audio: [1, 220500] -> log_cqt: [1, 108, 144] (time-major, BTC 입력 형식)."""
        x = audio.unsqueeze(1)  # [1, 1, L]
        pad_cqt = self.n_fft // 2
        pad_decim = DECIM_TAPS // 2
        octave_mags = []
        cur_hop = HOP_LENGTH

        for oct_idx in range(NUM_OCTAVES):
            # librosa.cqt 기본 pad_mode="constant" (zero padding, center=True)
            xp = F.pad(x, (pad_cqt, pad_cqt), mode="constant", value=0.0)
            proj = F.conv1d(xp, self.cqt_kernel, stride=cur_hop)  # [1, 48, T]
            # 길이 108로 고정 (옥타브 데시메이션 반올림으로 ±1프레임 차이 방지)
            proj = proj[:, :, :TIMESTEP]
            re = proj[:, :BINS_PER_OCTAVE, :]
            im = proj[:, BINS_PER_OCTAVE:, :]
            mag = th.sqrt(re * re + im * im + 1e-12)
            octave_mags.append(mag)

            if oct_idx < NUM_OCTAVES - 1:
                xd = F.pad(x, (pad_decim, pad_decim), mode="constant", value=0.0)
                x = F.conv1d(xd, self.decim_kernel, stride=2)
                cur_hop //= 2

        # 낮은 옥타브(C1)부터 높은 옥타브(C7) 순으로 결합 -> [1, 144, 108]
        octave_mags.reverse()
        cqt_mag = th.cat(octave_mags, dim=1)
        log_cqt = th.log(cqt_mag + 1e-6)
        return log_cqt.transpose(1, 2)  # [1, 108, 144]


class ExportableBtcLayerNorm(nn.Module):
    """BTC 원본 LayerNorm (std(unbiased=True) + eps=1e-6) 그대로 유지."""

    def __init__(self, features: int, eps: float = 1e-6) -> None:
        super().__init__()
        self.gamma = nn.Parameter(th.ones(features))
        self.beta = nn.Parameter(th.zeros(features))
        self.eps = eps
        self.inv_dof = 1.0 / float(features - 1)

    def forward(self, x: th.Tensor) -> th.Tensor:
        mean = x.mean(-1, keepdim=True)
        # 원본 BTC LayerNorm은 torch.Tensor.std(-1, keepdim=True) (unbiased=True, N-1 분모) 사용
        var = ((x - mean) ** 2).sum(-1, keepdim=True) * self.inv_dof
        std = th.sqrt(var)
        return self.gamma * (x - mean) / (std + self.eps) + self.beta


class ExportableMha(nn.Module):
    def __init__(self, depth: int, num_heads: int, bias_mask: th.Tensor) -> None:
        super().__init__()
        self.num_heads = num_heads
        self.head_dim = depth // num_heads
        self.query_scale = self.head_dim ** -0.5
        self.register_buffer("bias_mask", bias_mask)
        self.query_linear = nn.Linear(depth, depth, bias=False)
        self.key_linear = nn.Linear(depth, depth, bias=False)
        self.value_linear = nn.Linear(depth, depth, bias=False)
        self.output_linear = nn.Linear(depth, depth, bias=False)

    def forward(self, x: th.Tensor) -> th.Tensor:
        b, t, d = x.shape
        q = self.query_linear(x).view(b, t, self.num_heads, self.head_dim).permute(0, 2, 1, 3)
        k = self.key_linear(x).view(b, t, self.num_heads, self.head_dim).permute(0, 2, 1, 3)
        v = self.value_linear(x).view(b, t, self.num_heads, self.head_dim).permute(0, 2, 1, 3)
        q = q * self.query_scale
        logits = th.matmul(q, k.permute(0, 1, 3, 2)) + self.bias_mask
        weights = F.softmax(logits, dim=-1)
        ctx = th.matmul(weights, v)
        ctx = ctx.permute(0, 2, 1, 3).contiguous().view(b, t, d)
        return self.output_linear(ctx)


class ExportableConv(nn.Module):
    def __init__(self, in_ch: int, out_ch: int) -> None:
        super().__init__()
        self.conv = nn.Conv1d(in_ch, out_ch, kernel_size=3, padding=0)

    def forward(self, x: th.Tensor) -> th.Tensor:
        xp = F.pad(x.permute(0, 2, 1), (1, 1), mode="constant", value=0.0)
        return self.conv(xp).permute(0, 2, 1)


class ExportableFfn(nn.Module):
    def __init__(self, hidden: int, filter_size: int) -> None:
        super().__init__()
        self.layers = nn.ModuleList([
            ExportableConv(hidden, filter_size),
            ExportableConv(filter_size, hidden),
        ])

    def forward(self, x: th.Tensor) -> th.Tensor:
        # 원본 PositionwiseFeedForward는 두 conv 모두 뒤에 ReLU를 적용한다.
        for layer in self.layers:
            x = F.relu(layer(x))
        return x


class ExportableAttnBlock(nn.Module):
    def __init__(self, hidden: int, filter_size: int, num_heads: int, bias_mask: th.Tensor) -> None:
        super().__init__()
        self.multi_head_attention = ExportableMha(hidden, num_heads, bias_mask)
        self.positionwise_convolution = ExportableFfn(hidden, filter_size)
        self.layer_norm_mha = ExportableBtcLayerNorm(hidden)
        self.layer_norm_ffn = ExportableBtcLayerNorm(hidden)

    def forward(self, x: th.Tensor) -> th.Tensor:
        x = x + self.multi_head_attention(self.layer_norm_mha(x))
        x = x + self.positionwise_convolution(self.layer_norm_ffn(x))
        return x


class ExportableBiAttn(nn.Module):
    def __init__(self, hidden: int, filter_size: int, num_heads: int, fwd_mask: th.Tensor, bwd_mask: th.Tensor) -> None:
        super().__init__()
        self.attn_block = ExportableAttnBlock(hidden, filter_size, num_heads, fwd_mask)
        self.backward_attn_block = ExportableAttnBlock(hidden, filter_size, num_heads, bwd_mask)
        self.linear = nn.Linear(hidden * 2, hidden)

    def forward(self, x: th.Tensor) -> th.Tensor:
        fwd = self.attn_block(x)
        bwd = self.backward_attn_block(x)
        return self.linear(th.cat([fwd, bwd], dim=2))


class ExportableBtcEndToEnd(nn.Module):
    """[1, 220500] 22.05kHz mono audio -> [1, 108, 170] chord logits."""

    def __init__(self, mean: float, std: float) -> None:
        super().__init__()
        self.cqt = RealMultiOctaveCqt()
        self.register_buffer("norm_mean", th.tensor(float(mean), dtype=th.float32))
        self.register_buffer("norm_std", th.tensor(float(std), dtype=th.float32))

        hidden = 128
        num_layers = 8
        num_heads = 4
        filter_size = 128

        # Positional timing signal (원본 _gen_timing_signal)
        pos = np.arange(TIMESTEP, dtype=np.float64)
        half = hidden // 2
        inc = math.log(1e4) / float(half - 1)
        inv = np.exp(np.arange(half, dtype=np.float64) * -inc)
        scaled = pos[:, None] * inv[None, :]
        timing = np.concatenate([np.sin(scaled), np.cos(scaled)], axis=1).astype(np.float32)[None, :, :]
        self.register_buffer("timing_signal", th.from_numpy(timing))

        # Causal / anti-causal attention masks (-1e9 대신 -inf와 softmax 수치 동등하면서 ONNX 안전한 -1e9 사용)
        triu = np.triu(np.full((TIMESTEP, TIMESTEP), -1e9, dtype=np.float32), 1)
        fwd_mask = th.from_numpy(triu)[None, None, :, :]
        bwd_mask = fwd_mask.transpose(2, 3).contiguous()

        self.embedding_proj = nn.Linear(N_BINS, hidden, bias=False)
        self.layers = nn.ModuleList([
            ExportableBiAttn(hidden, filter_size, num_heads, fwd_mask, bwd_mask)
            for _ in range(num_layers)
        ])
        self.layer_norm = ExportableBtcLayerNorm(hidden)
        self.output_projection = nn.Linear(hidden, NUM_CHORDS)

    def load_btc_state_dict(self, sd: dict) -> None:
        mapped = {}
        for k, v in sd.items():
            if k.startswith("output_layer.lstm."):
                continue  # 추론 미사용 LSTM 제외
            if k == "self_attn_layers.embedding_proj.weight":
                mapped["embedding_proj.weight"] = v
            elif k.startswith("self_attn_layers.self_attn_layers."):
                mapped["layers." + k[len("self_attn_layers.self_attn_layers."):]] = v
            elif k.startswith("self_attn_layers.layer_norm."):
                mapped["layer_norm." + k[len("self_attn_layers.layer_norm."):]] = v
            elif k.startswith("output_layer.output_projection."):
                mapped["output_projection." + k[len("output_layer.output_projection."):]] = v
            else:
                raise KeyError(f"예상치 못한 체크포인트 키: {k}")
        missing, unexpected = self.load_state_dict(mapped, strict=False)
        # cqt / norm / timing / bias_mask 버퍼만 strict=False에서 제외되어야 한다.
        non_buf_missing = [m for m in missing if not any(
            m.endswith(s) for s in ("cqt_kernel", "decim_kernel", "norm_mean", "norm_std", "timing_signal", "bias_mask")
        )]
        assert not non_buf_missing, f"누락된 가중치: {non_buf_missing}"
        assert not unexpected, f"예상치 못한 가중치: {unexpected}"

    def forward(self, audio: th.Tensor) -> th.Tensor:
        feat = self.cqt(audio)  # [1, 108, 144]
        feat = (feat - self.norm_mean) / self.norm_std
        x = self.embedding_proj(feat) + self.timing_signal
        for layer in self.layers:
            x = layer(x)
        x = self.layer_norm(x)
        return self.output_projection(x)  # [1, 108, 170]


def _idx2voca_chord() -> dict:
    roots = ["C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"]
    qualities = ["min", "maj", "dim", "aug", "min6", "maj6", "min7", "minmaj7", "maj7", "7", "dim7", "hdim7", "sus2", "sus4"]
    table = {168: "X", 169: "N"}
    for i in range(168):
        r = roots[i // 14]
        q = qualities[i % 14]
        table[i] = r if q == "maj" else f"{r}:{q}"
    return table


def extract_ckpt_parts(ckpt: dict) -> tuple[dict, float, float]:
    """BTC-ISMIR19(.pt)과 ChordMini(.pth) 체크포인트 형식을 모두 읽는다."""
    if "model_state_dict" in ckpt:
        sd = ckpt["model_state_dict"]
        norm = ckpt["normalization"]
        mean = float(norm["mean"].item() if hasattr(norm["mean"], "item") else norm["mean"])
        std = float(norm["std"].item() if hasattr(norm["std"], "item") else norm["std"])
    else:
        sd = ckpt["model"]
        mean = float(ckpt["mean"])
        std = float(ckpt["std"])
    return sd, mean, std


def verify(btc_dir: str, onnx_path: str, sd: dict, mean: float, std: float) -> None:
    if not hasattr(np, "float"):
        np.float = float  # BTC 원본 _gen_timing_signal의 구버전 NumPy 호환
    sys.path.insert(0, btc_dir)
    from btc_model import BTC_model
    from utils.hparams import HParams
    idx2voca_chord = _idx2voca_chord

    import yaml
    with open(os.path.join(btc_dir, "run_config.yaml"), "r") as f:
        cfg = HParams(**yaml.safe_load(f))
    cfg.feature["large_voca"] = True
    cfg.model["num_chords"] = NUM_CHORDS
    cfg.model["probs_out"] = True

    ref_model = BTC_model(config=cfg.model)
    ref_model.load_state_dict(sd)
    ref_model.eval()

    # example.mp3 전체에서 여러 10초 청크를 검증
    audio_path = os.path.join(btc_dir, "test", "example.mp3")
    y, _ = librosa.load(audio_path, sr=SR, mono=True)
    log(f"검증 오디오 로드: {len(y)} 샘플 ({len(y)/SR:.1f}초)")

    sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])
    in_meta = sess.get_inputs()[0]
    out_meta = sess.get_outputs()[0]
    assert in_meta.name == "audio" and in_meta.shape == [1, CHUNK_SAMPLES], f"입력 shape 불일치: {in_meta}"
    assert out_meta.name == "logits" and out_meta.shape == [1, TIMESTEP, NUM_CHORDS], f"출력 shape 불일치: {out_meta}"

    num_chunks = min(6, len(y) // CHUNK_SAMPLES)
    all_ref_logits = []
    all_ort_logits = []
    idx_to_chord = idx2voca_chord()

    t0 = time.perf_counter()
    for c in range(num_chunks):
        chunk = y[c * CHUNK_SAMPLES:(c + 1) * CHUNK_SAMPLES].astype(np.float32)
        cqt_ref = librosa.cqt(chunk, sr=SR, n_bins=N_BINS, bins_per_octave=BINS_PER_OCTAVE, hop_length=HOP_LENGTH)
        feat_ref = (np.log(np.abs(cqt_ref) + 1e-6).T - mean) / std  # [108, 144]
        with th.no_grad():
            feat_t = th.from_numpy(feat_ref.astype(np.float32)).unsqueeze(0)
            hidden, _ = ref_model.self_attn_layers(feat_t)
            logits_ref = ref_model.output_layer(hidden).numpy()[0]  # [108, 170]
        logits_ort = sess.run(["logits"], {"audio": chunk[None, :]})[0][0]
        assert np.all(np.isfinite(logits_ort)), "ONNX 출력에 NaN/Inf 존재"
        all_ref_logits.append(logits_ref)
        all_ort_logits.append(logits_ort)
    elapsed = time.perf_counter() - t0

    ref_cat = np.concatenate(all_ref_logits, axis=0)
    ort_cat = np.concatenate(all_ort_logits, axis=0)
    corr = float(np.corrcoef(ref_cat.ravel(), ort_cat.ravel())[0, 1])
    rel_rms = float(np.linalg.norm(ref_cat - ort_cat) / (np.linalg.norm(ref_cat) + 1e-9))
    ref_pred = ref_cat.argmax(axis=-1)
    ort_pred = ort_cat.argmax(axis=-1)
    agree = float(np.mean(ref_pred == ort_pred))

    # 루트·메이저/마이너 기준 일치율도 확인
    def majmin(idx: int) -> int:
        if idx >= 168:
            return -1
        root = idx // 14
        q = idx % 14
        is_min = q in (0, 2, 4, 6, 7, 10, 11)
        return root * 2 + (1 if is_min else 0)

    mm_agree = float(np.mean([majmin(int(a)) == majmin(int(b)) for a, b in zip(ref_pred, ort_pred)]))

    log(f"검증 결과 ({num_chunks}청크 = {num_chunks*10}초, ORT CPU {elapsed*1000:.0f}ms):")
    log(f"  logits corr   = {corr:.6f}")
    log(f"  logits relRMS = {rel_rms:.6f}")
    log(f"  170종 argmax 일치율 = {agree*100:.2f}%")
    log(f"  Maj/min 일치율      = {mm_agree*100:.2f}%")
    sample_chords = [idx_to_chord[int(p)] for p in ort_pred[:16]]
    log(f"  첫 16프레임 예측: {sample_chords}")

    assert corr > 0.995, f"로짓 상관계수 부족: {corr}"
    assert rel_rms < 0.1, f"로짓 상대 RMS 오차 과대: {rel_rms}"
    assert agree > 0.95, f"170종 일치율 부족: {agree}"


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("out_dir")
    parser.add_argument("--ckpt", default="/tmp/bandmr-chordmini/ChordMini/checkpoints/btc_model_best.pth")
    parser.add_argument("--btc-dir", default="/tmp/bandmr-btc/BTC-ISMIR19")
    parser.add_argument("--out-name", default="chordmini_btc_170.onnx")
    args = parser.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    log(f"체크포인트 로드: {args.ckpt}")
    ckpt = th.load(args.ckpt, map_location="cpu", weights_only=False)
    sd, mean, std = extract_ckpt_parts(ckpt)
    log(f"정규화 통계: mean={mean:.6f}, std={std:.6f}")

    model = ExportableBtcEndToEnd(mean=mean, std=std)
    model.load_btc_state_dict(sd)
    model.eval()

    # CQT 자체 정밀도 사전 확인
    y_test, _ = librosa.load(os.path.join(args.btc_dir, "test", "example.mp3"), sr=SR, mono=True, duration=10.0)
    with th.no_grad():
        cqt_pt = model.cqt(th.from_numpy(y_test.astype(np.float32))[None, :])[0].numpy()  # [108, 144]
    cqt_ref = np.log(np.abs(librosa.cqt(y_test, sr=SR, n_bins=N_BINS, bins_per_octave=BINS_PER_OCTAVE, hop_length=HOP_LENGTH)) + 1e-6).T
    cqt_corr = float(np.corrcoef(cqt_pt.ravel(), cqt_ref.ravel())[0, 1])
    cqt_mae = float(np.mean(np.abs(cqt_pt - cqt_ref)))
    log(f"CQT 검증: corr={cqt_corr:.6f}, MAE={cqt_mae:.6f}")

    onnx_path = os.path.join(args.out_dir, args.out_name)
    dummy = th.zeros((1, CHUNK_SAMPLES), dtype=th.float32)
    log(f"ONNX export 시작 -> {onnx_path}")
    th.onnx.export(
        model,
        (dummy,),
        onnx_path,
        input_names=["audio"],
        output_names=["logits"],
        opset_version=18,
        do_constant_folding=False,
        dynamo=False,
    )
    onnx_model = onnx.load(onnx_path)
    onnx.checker.check_model(onnx_model)
    size_bytes = os.path.getsize(onnx_path)
    digest = sha256(onnx_path)
    log(f"ONNX 저장 완료: {size_bytes:,} bytes ({size_bytes / (1024*1024):.2f} MB), SHA-256={digest}")

    verify(args.btc_dir, onnx_path, sd, mean, std)
    log("ALL_OK")


if __name__ == "__main__":
    main()
