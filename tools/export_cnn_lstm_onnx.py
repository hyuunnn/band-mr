#!/usr/bin/env python3
"""ISMIR 2019 Chord-CNN-LSTM (5-Fold) -> ONNX(fp32) 변환 + 검증.

사용법:
  python export_cnn_lstm_onnx.py <출력폴더> --repo-dir <ISMIR2019 저장소 경로> \
    --test-audio <검증 오디오 경로> [--out-name chord_cnn_lstm.onnx]

원본 저장소:
- Music X Lab (ISMIR 2019): https://github.com/music-x-lab/ISMIR2019-Large-Vocabulary-Chord-Recognition (MIT)
  체크포인트: cache_data/joint_chord_net_ismir_naive_v1.0_reweight(0.0,10.0)_s{0..4}.best.sdict

변환 설계:
- 입력: 22,050 Hz 모노 오디오 고정 길이 [1, 220500] (10초 청크, BTC 모델과 동일)
- 전처리 내장: multi-octave CQT (n_bins=252, bins_per_octave=36, hop_length=512, fmin=C1) -> |CQT|
  원본 CQTV2(hybrid_cqt, fmin=F#0, n_bins=288)의 [18:270] 슬라이스(C1..B7)와 실수 Conv1d +
  Kaiser 저역통과 데시메이션으로 등가 구현한다.
- 본체: 5개 폴드(s0..s4) ChordNet(CNN + BiLSTM + FC)을 병렬 실행해 각 헤드별 softmax 확률을
  평균낸 뒤, BTC 프레임 중심(t * 2048 = 4 * t @ hop 512)에 맞춘 3프레임 평균 풀링으로 [1, 108, 93]을 출력한다.
- 출력 [1, 108, 93] 채널 구성:
  - [0:73]  triad 확률 (0=N, 1..72=6품질 × 12루트)
  - [73:86] bass 확률 (0=N, 1..12=C..B)
  - [86:90] seventh 확률 (0=none, 1=add_7, 2=add_b7, 3=add_bb7)
  - [90:93] thirteenth 확률 (0=none, 1=add_13/6, 2=add_b13)
  (추론에 쓰지 않는 condition_linear, 9th/11th 헤드, 옵티마이저 상태는 제외한다.)
"""
import argparse
import hashlib
import math
import os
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
CHUNK_SAMPLES = 220500  # 10.0s @ 22,050 Hz (BTC와 동일)
HOP_LENGTH = 512
N_BINS = 252
BINS_PER_OCTAVE = 36
NUM_OCTAVES = N_BINS // BINS_PER_OCTAVE  # 7 (C1..B7)
RAW_FRAMES = CHUNK_SAMPLES // HOP_LENGTH + 1  # 431
OUT_TIMESTEP = 108  # BTC와 동일한 108프레임 (hop 2048)
DECIM_TAPS = 63
NUM_FOLDS = 5

OUT_TRIAD = 73
OUT_BASS = 13
OUT_SEVENTH = 4
OUT_THIRTEENTH = 3
OUT_TOTAL = OUT_TRIAD + OUT_BASS + OUT_SEVENTH + OUT_THIRTEENTH  # 93


def log(msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class RealMultiOctaveCqt252(nn.Module):
    """librosa.cqt(sr=22050, n_bins=252, bpo=36, hop_length=512, fmin=C1) 실수 등가 구현."""

    def __init__(self) -> None:
        super().__init__()
        fmin = float(librosa.note_to_hz("C1"))
        freqs = librosa.cqt_frequencies(N_BINS, fmin=fmin, bins_per_octave=BINS_PER_OCTAVE)
        top_freqs = freqs[-BINS_PER_OCTAVE:]

        basis, lengths = librosa.filters.wavelet(
            freqs=top_freqs,
            sr=SR,
            window="hann",
            filter_scale=1.0,
            pad_fft=True,
            norm=1,
        )
        self.n_fft = basis.shape[1]
        scaled_basis = basis * np.sqrt(lengths)[:, None]
        w_re = np.real(scaled_basis).astype(np.float32)
        w_im = (-np.imag(scaled_basis)).astype(np.float32)
        kernel = np.concatenate([w_re, w_im], axis=0)[:, None, :]  # [72, 1, n_fft]
        self.register_buffer("cqt_kernel", th.from_numpy(kernel))

        fir = scipy.signal.firwin(DECIM_TAPS, cutoff=0.45, window=("kaiser", 8.5)).astype(np.float32)
        fir *= math.sqrt(2.0)
        self.register_buffer("decim_kernel", th.from_numpy(fir[None, None, :]))

    def forward(self, audio: th.Tensor) -> th.Tensor:
        """audio: [1, 220500] -> |CQT|: [1, 431, 252]."""
        x = audio.unsqueeze(1)  # [1, 1, L]
        pad_cqt = self.n_fft // 2
        pad_decim = DECIM_TAPS // 2
        octave_mags = []
        cur_hop = HOP_LENGTH

        for oct_idx in range(NUM_OCTAVES):
            xp = F.pad(x, (pad_cqt, pad_cqt), mode="constant", value=0.0)
            proj = F.conv1d(xp, self.cqt_kernel, stride=cur_hop)[:, :, :RAW_FRAMES]
            re = proj[:, :BINS_PER_OCTAVE, :]
            im = proj[:, BINS_PER_OCTAVE:, :]
            mag = th.sqrt(re * re + im * im + 1e-12)
            octave_mags.append(mag)

            if oct_idx < NUM_OCTAVES - 1:
                xd = F.pad(x, (pad_decim, pad_decim), mode="constant", value=0.0)
                x = F.conv1d(xd, self.decim_kernel, stride=2)
                cur_hop //= 2

        octave_mags.reverse()
        cqt_mag = th.cat(octave_mags, dim=1)  # [1, 252, 431]
        return cqt_mag.transpose(1, 2)  # [1, 431, 252]


class CNNFeatureExtractor(nn.Module):
    def __init__(self) -> None:
        super().__init__()
        self.conv1a = nn.Conv2d(1, 16, (3, 3), padding=(1, 1))
        self.norm1a = nn.InstanceNorm2d(16)
        self.conv1b = nn.Conv2d(16, 16, (3, 3), padding=(1, 1))
        self.norm1b = nn.InstanceNorm2d(16)
        self.conv1c = nn.Conv2d(16, 16, (3, 3), padding=(1, 1))
        self.norm1c = nn.InstanceNorm2d(16)
        self.pool1 = nn.MaxPool2d((1, 3))
        self.conv2a = nn.Conv2d(16, 32, (3, 3), padding=(1, 1))
        self.norm2a = nn.InstanceNorm2d(32)
        self.conv2b = nn.Conv2d(32, 32, (3, 3), padding=(1, 1))
        self.norm2b = nn.InstanceNorm2d(32)
        self.conv2c = nn.Conv2d(32, 32, (3, 3), padding=(1, 1))
        self.norm2c = nn.InstanceNorm2d(32)
        self.pool2 = nn.MaxPool2d((1, 3))
        self.conv3a = nn.Conv2d(32, 64, (3, 3), padding=(1, 1))
        self.norm3a = nn.InstanceNorm2d(64)
        self.conv3b = nn.Conv2d(64, 64, (3, 3), padding=(1, 1))
        self.norm3b = nn.InstanceNorm2d(64)
        self.pool3 = nn.MaxPool2d((1, 4))
        self.conv4a = nn.Conv2d(64, 80, (3, 3), padding=(1, 0))
        self.norm4a = nn.InstanceNorm2d(80)
        self.conv4b = nn.Conv2d(80, 80, (3, 3), padding=(1, 0))
        self.norm4b = nn.InstanceNorm2d(80)

    def forward(self, x: th.Tensor) -> th.Tensor:
        b, t, _ = x.shape
        x = x.view(b, 1, t, N_BINS)
        x = F.selu(self.norm1a(self.conv1a(x)))
        x = F.selu(self.norm1b(self.conv1b(x)))
        x = F.selu(self.norm1c(self.conv1c(x)))
        x = self.pool1(x)
        x = F.selu(self.norm2a(self.conv2a(x)))
        x = F.selu(self.norm2b(self.conv2b(x)))
        x = F.selu(self.norm2c(self.conv2c(x)))
        x = self.pool2(x)
        x = F.selu(self.norm3a(self.conv3a(x)))
        x = F.selu(self.norm3b(self.conv3b(x)))
        x = self.pool3(x)
        x = F.selu(self.norm4a(self.conv4a(x)))
        x = F.selu(self.norm4b(self.conv4b(x)))
        return x.transpose(1, 2).contiguous().view(b, t, 240)


class SingleFoldChordNet(nn.Module):
    def __init__(self) -> None:
        super().__init__()
        self.audio_feature_block = CNNFeatureExtractor()
        self.lstm1 = nn.LSTM(
            input_size=240,
            hidden_size=96,
            num_layers=1,
            bidirectional=True,
            batch_first=True,
        )
        # 100개 출력 중 triad(0:73), bass(73:86), 7th(86:90), 13th(97:100)만 93차원으로 압축해 유지
        self.final_fc1 = nn.Linear(192, OUT_TOTAL)

    def forward(self, x: th.Tensor) -> th.Tensor:
        x = self.audio_feature_block(x)
        x, _ = self.lstm1(x)
        logits = self.final_fc1(x)  # [1, 431, 93]
        p_triad = F.softmax(logits[:, :, 0:73], dim=-1)
        p_bass = F.softmax(logits[:, :, 73:86], dim=-1)
        p_7 = F.softmax(logits[:, :, 86:90], dim=-1)
        p_13 = F.softmax(logits[:, :, 90:93], dim=-1)
        return th.cat([p_triad, p_bass, p_7, p_13], dim=-1)  # [1, 431, 93]


class ExportableCnnLstmEndToEnd(nn.Module):
    """[1, 220500] 22.05kHz mono -> [1, 108, 93] (5-fold 평균 확률, BTC 프레임 정렬)."""

    def __init__(self) -> None:
        super().__init__()
        self.cqt = RealMultiOctaveCqt252()
        self.folds = nn.ModuleList([SingleFoldChordNet() for _ in range(NUM_FOLDS)])

    def forward(self, audio: th.Tensor) -> th.Tensor:
        cqt = self.cqt(audio)  # [1, 431, 252]
        probs = self.folds[0](cqt)
        for i in range(1, NUM_FOLDS):
            probs = probs + self.folds[i](cqt)
        probs = probs * (1.0 / NUM_FOLDS)  # [1, 431, 93]
        # BTC 프레임 t(중심 4*t)에 맞춰 kernel=3, stride=4, padding=1 평균 풀링 -> [1, 108, 93]
        aligned = F.avg_pool1d(
            probs.transpose(1, 2),
            kernel_size=3,
            stride=4,
            padding=1,
            count_include_pad=False,
        )
        return aligned.transpose(1, 2)  # [1, 108, 93]


def load_fold_weights(model: ExportableCnnLstmEndToEnd, repo_dir: str) -> None:
    keep_rows = list(range(0, 90)) + list(range(97, 100))  # 73 + 13 + 4 + 3 = 93
    for i in range(NUM_FOLDS):
        ckpt_path = os.path.join(
            repo_dir,
            "cache_data",
            f"joint_chord_net_ismir_naive_v1.0_reweight(0.0,10.0)_s{i}.best.sdict",
        )
        raw = th.load(ckpt_path, map_location="cpu", weights_only=False)["net"]
        filtered = {}
        for k, v in raw.items():
            if k.startswith("condition_linear"):
                continue
            if k == "final_fc1.weight":
                filtered[k] = v[keep_rows, :].clone()
            elif k == "final_fc1.bias":
                filtered[k] = v[keep_rows].clone()
            else:
                filtered[k] = v
        model.folds[i].load_state_dict(filtered, strict=True)


def verify(repo_dir: str, onnx_path: str, test_audio: str) -> None:
    log(f"검증 시작: {test_audio}")
    audio, _ = librosa.load(test_audio, sr=SR, mono=True, duration=60.0)
    num_chunks = max(1, math.ceil(len(audio) / CHUNK_SAMPLES))
    sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])

    ref_folds = []
    keep_rows = list(range(0, 90)) + list(range(97, 100))
    for i in range(NUM_FOLDS):
        f = SingleFoldChordNet()
        ckpt = os.path.join(
            repo_dir,
            "cache_data",
            f"joint_chord_net_ismir_naive_v1.0_reweight(0.0,10.0)_s{i}.best.sdict",
        )
        raw = th.load(ckpt, map_location="cpu", weights_only=False)["net"]
        sd = {}
        for k, v in raw.items():
            if k.startswith("condition_linear"):
                continue
            sd[k] = v[keep_rows] if k in ("final_fc1.weight", "final_fc1.bias") else v
        f.load_state_dict(sd, strict=True)
        f.eval()
        ref_folds.append(f)

    ref_all = []
    ort_all = []
    t_ort = 0.0
    for c_idx in range(num_chunks):
        seg = audio[c_idx * CHUNK_SAMPLES : (c_idx + 1) * CHUNK_SAMPLES]
        if len(seg) < CHUNK_SAMPLES:
            seg = np.pad(seg, (0, CHUNK_SAMPLES - len(seg)))
        seg = seg.astype(np.float32)

        # 원본 librosa.core.hybrid_cqt(tuning=0.0, A4=440Hz 고정) + PyTorch 5-fold 참조
        cqt_ref = np.abs(
            librosa.core.hybrid_cqt(
                seg,
                sr=SR,
                bins_per_octave=BINS_PER_OCTAVE,
                fmin=librosa.note_to_hz("F#0"),
                n_bins=288,
                tuning=0.0,
                hop_length=HOP_LENGTH,
            )
        ).T.astype(np.float32)[:, 18 : 18 + N_BINS]
        x_ref = th.from_numpy(cqt_ref)[None, :, :]
        with th.no_grad():
            p_sum = sum(f(x_ref) for f in ref_folds) / NUM_FOLDS
            p_ref = F.avg_pool1d(
                p_sum.transpose(1, 2),
                kernel_size=3,
                stride=4,
                padding=1,
                count_include_pad=False,
            ).transpose(1, 2)[0].numpy()

        t0 = time.time()
        p_ort = sess.run(None, {"audio": seg[None, :]})[0][0]
        t_ort += time.time() - t0
        ref_all.append(p_ref)
        ort_all.append(p_ort)

    ref_cat = np.concatenate(ref_all, axis=0)
    ort_cat = np.concatenate(ort_all, axis=0)
    assert np.isfinite(ort_cat).all(), "ONNX 출력에 비유한 값(NaN/Inf)이 포함됨"

    heads = [
        ("triad(73)", 0, 73, 0.99, 0.95),
        ("bass(13)", 73, 86, 0.99, 0.96),
        ("7th(4)", 86, 90, 0.97, 0.88),
        ("13th(3)", 90, 93, 0.99, 0.95),
    ]
    log(f"ONNX 추론 시간({num_chunks}청크 = {num_chunks*10}초): {t_ort:.3f}s ({t_ort/num_chunks*1000:.1f}ms/청크)")
    for name, s, e, min_corr, min_agree in heads:
        r = ref_cat[:, s:e]
        o = ort_cat[:, s:e]
        corr = float(np.corrcoef(r.ravel(), o.ravel())[0, 1])
        rel_rms = float(np.linalg.norm(r - o) / max(np.linalg.norm(r), 1e-12))
        agree = float((r.argmax(-1) == o.argmax(-1)).mean())
        log(f"  {name:10s}: corr={corr:.6f}, relRMS={rel_rms:.6f}, argmax_agree={agree*100:.2f}%")
        assert corr > min_corr, f"{name} 상관계수 부족: {corr}"
        assert agree > min_agree, f"{name} 일치율 부족: {agree}"


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("out_dir")
    parser.add_argument("--repo-dir", required=True)
    parser.add_argument("--test-audio", required=True)
    parser.add_argument("--out-name", default="chord_cnn_lstm.onnx")
    args = parser.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    out_path = os.path.join(args.out_dir, args.out_name)

    model = ExportableCnnLstmEndToEnd()
    load_fold_weights(model, args.repo_dir)
    model.eval()

    dummy = th.zeros(1, CHUNK_SAMPLES, dtype=th.float32)
    log(f"ONNX 내보내기 시작: {out_path}")
    th.onnx.export(
        model,
        (dummy,),
        out_path,
        export_params=True,
        opset_version=18,
        do_constant_folding=False,
        input_names=["audio"],
        output_names=["probs"],
        dynamo=False,
    )
    onnx_model = onnx.load(out_path)
    onnx.checker.check_model(onnx_model)

    size = os.path.getsize(out_path)
    digest = sha256(out_path)
    log(f"완료: {out_path} ({size:,} bytes = {size / (1024*1024):.2f} MB), SHA-256={digest}")

    verify(args.repo_dir, out_path, args.test_audio)
    log("ALL_OK")


if __name__ == "__main__":
    main()
