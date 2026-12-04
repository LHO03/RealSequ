"""FP32 KF-DeBERTa base + registered last-two-block/head delta; inference only."""
import hashlib
from importlib.metadata import version
import json
import os
from pathlib import Path

from .bio import LABELS, decode_bio, offsets_for_source, window_tokens

MODEL_ID = "kakaobank/kf-deberta-base"
REVISION = "363b171d71443b0874b0bf9cea053eb5b1650633"
CHECKPOINT_SHA256 = "5386be68b1af368713df8b13ed500d43e23783ed3de34801c99373ecccb317c9"
THRESHOLD = 0.7
BASE_SHA256 = {
    "config.json": "4cba21a6fb53b5d75e2b7af83756eeb6d5e8a471164130999be395e1b8ff0848",
    "pytorch_model.bin": "3cd6cd7811b3c9190e97cae7eb41571c2bc0076431baae7d41d449a8c1c18c6c",
    "tokenizer.json": "915388090e2d63e3869c54b5334d6005e453a51de12088d908175dd765fd8372",
    "tokenizer_config.json": "d9273237da0f2143974a8eccdc50a733fcda064528299f7295e6434226cdbda1",
    "special_tokens_map.json": "311de3f4eed9d76a43bf0d71f10e62e086ca65ccce9f15d5da0d2098bf519ecc",
    "vocab.txt": "f0b8ae70418060f22ec301511a6337ad49a7fb0f60a8bf9091b373aba9c0c3e0",
}


def sha256_file(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(8 * 1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def metadata(checkpoint_sha=CHECKPOINT_SHA256, tokenizer_version="not-loaded"):
    return dict(modelId=MODEL_ID, revision=REVISION, checkpointSha256=checkpoint_sha,
                threshold=THRESHOLD, tokenizerVersion=tokenizer_version)


class KfEngine:
    def __init__(self, base, checkpoint, device="auto", batch_windows=8, cpu_threads=4):
        # No network, remote code, optimizer, backward pass, or experiment import.
        os.environ["HF_HUB_OFFLINE"] = "1"
        os.environ["TRANSFORMERS_OFFLINE"] = "1"
        os.environ["TOKENIZERS_PARALLELISM"] = "false"
        import torch
        from torch import nn
        from transformers import AutoModel, AutoTokenizer

        if device not in ("auto", "cpu", "cuda"):
            raise ValueError("device must be auto, cpu, or cuda")
        if type(batch_windows) is not int or batch_windows < 1:
            raise ValueError("batch_windows must be positive")
        torch.set_num_threads(cpu_threads)
        self.device = torch.device("cuda" if device == "auto" and torch.cuda.is_available()
                                   else "cpu" if device == "auto" else device)
        if self.device.type == "cuda" and not torch.cuda.is_available():
            raise RuntimeError("CUDA was requested but is unavailable")
        self.batch_windows = batch_windows
        base, checkpoint = Path(base).resolve(), Path(checkpoint).resolve()
        actual_sha = sha256_file(checkpoint)
        if actual_sha != CHECKPOINT_SHA256:
            raise ValueError("Checkpoint SHA-256 does not match the registered partial-finetune artifact")
        if any(sha256_file(base / name) != expected for name, expected in BASE_SHA256.items()):
            raise ValueError("Base/tokenizer SHA-256 does not match the registered local artifact")
        if (base / "model.safetensors").exists() or (base / "model.safetensors.index.json").exists():
            raise ValueError("Unregistered alternate base weights are present")
        config = json.loads((base / "config.json").read_text(encoding="utf-8"))
        if config.get("model_type") != "deberta-v2" or config.get("hidden_size") != 768:
            raise ValueError("Expected the KF-DeBERTa base configuration")
        self.tokenizer = AutoTokenizer.from_pretrained(
            base, local_files_only=True, use_fast=True, trust_remote_code=False)
        if not self.tokenizer.is_fast:
            raise ValueError("Source-preserving fast tokenizer is required")
        self.pad, self.cls, self.sep = (self.tokenizer.pad_token_id,
                                       self.tokenizer.cls_token_id, self.tokenizer.sep_token_id)
        if any(type(token) is not int or token < 0 for token in (self.pad, self.cls, self.sep)):
            raise ValueError("Tokenizer special IDs are missing")
        plain = self.tokenizer("test", add_special_tokens=False)["input_ids"]
        if self.tokenizer("test", add_special_tokens=True)["input_ids"] != [self.cls] + plain + [self.sep]:
            raise ValueError("Expected CLS/text/SEP tokenizer layout")
        backbone, loading = AutoModel.from_pretrained(
            base, local_files_only=True, trust_remote_code=False, torch_dtype=torch.float32,
            output_loading_info=True, attn_implementation="eager", use_safetensors=False)
        if any(loading.get(key) for key in ("missing_keys", "mismatched_keys", "error_msgs")):
            raise ValueError("Base checkpoint contains missing or mismatched effective weights")
        blocks = getattr(getattr(backbone, "encoder", None), "layer", None)
        if blocks is None or len(blocks) != 12:
            raise ValueError("Expected twelve KF-DeBERTa Transformer blocks")
        prefixes = ["encoder.layer.10", "encoder.layer.11"]
        head = nn.Sequential(nn.Dropout(.1), nn.Linear(768, len(LABELS)))
        payload = torch.load(checkpoint, map_location="cpu", weights_only=True)
        expected_meta = dict(format_version=1, key="kf_deberta", model_id=MODEL_ID,
                             revision=REVISION, model_type="deberta-v2", labels=list(LABELS),
                             hidden_size=768, phase="partial_finetune", block_prefixes=prefixes)
        if (not isinstance(payload, dict)
                or set(payload) != set(expected_meta) | {"backbone_state", "head_state"}
                or any(payload[key] != value for key, value in expected_meta.items())):
            raise ValueError("Checkpoint model/revision/phase/BIO contract mismatch")
        current = backbone.state_dict()
        targets = (({name: value for name, value in current.items()
                     if any(name.startswith(prefix + ".") for prefix in prefixes)}, payload["backbone_state"]),
                   (head.state_dict(), payload["head_state"]))
        for target, source in targets:
            if not isinstance(source, dict) or set(source) != set(target):
                raise ValueError("Checkpoint tensor scope mismatch")
            for name, value in source.items():
                if (not isinstance(value, torch.Tensor) or value.shape != target[name].shape
                        or value.dtype != target[name].dtype
                        or (value.is_floating_point() and not bool(torch.isfinite(value).all()))):
                    raise ValueError("Checkpoint tensor is invalid")
        with torch.no_grad():
            for target, source in targets:
                for name, value in source.items():
                    target[name].copy_(value)
        del payload, current, targets
        self.backbone = backbone.to(device=self.device, dtype=torch.float32).eval()
        self.head = head.to(device=self.device, dtype=torch.float32).eval()
        self.backbone.requires_grad_(False)
        self.head.requires_grad_(False)
        self.metadata = metadata(actual_sha,
            type(self.tokenizer).__name__ + ";transformers=" + version("transformers")
            + ";tokenizers=" + version("tokenizers"))

    def analyze(self, text):
        import numpy as np
        import torch
        encoded = self.tokenizer(text, add_special_tokens=False, return_offsets_mapping=True,
                                 truncation=False, verbose=False)
        ids = encoded["input_ids"]
        offsets = offsets_for_source(text, encoded["offset_mapping"])
        if len(ids) != len(offsets) or any(type(value) is not int or value < 0 for value in ids):
            raise ValueError("Tokenizer returned incompatible source offsets")
        windows = window_tokens(ids, self.cls, self.sep)
        probabilities = np.zeros((len(ids), len(LABELS)), np.float32)
        coverage = np.zeros(len(ids), np.int32)
        with torch.inference_mode():
            for first in range(0, len(windows), self.batch_windows):
                batch = windows[first:first + self.batch_windows]
                width = max(len(sequence) for _, _, sequence in batch)
                input_ids = torch.tensor([seq + [self.pad] * (width - len(seq)) for _, _, seq in batch],
                                         dtype=torch.long, device=self.device)
                attention_mask = torch.tensor([[1] * len(seq) + [0] * (width - len(seq)) for _, _, seq in batch],
                                              dtype=torch.long, device=self.device)
                hidden = self.backbone(input_ids=input_ids, attention_mask=attention_mask,
                                       return_dict=True).last_hidden_state
                if hidden.dtype != torch.float32:
                    raise RuntimeError("Backbone returned non-FP32 hidden states")
                logits = self.head(hidden)
                values = logits.softmax(dim=-1).cpu().numpy()
                if not np.isfinite(values).all():
                    raise RuntimeError("Nonfinite inference probabilities")
                for position, (start, stop, _) in enumerate(batch):
                    probabilities[start:stop] += values[position, 1:1 + stop - start]
                    coverage[start:stop] += 1
                del input_ids, attention_mask, hidden, logits, values
        if len(coverage):
            if not (coverage > 0).all():
                raise RuntimeError("Uncovered source tokens")
            np.divide(probabilities, coverage[:, None], out=probabilities)
        return decode_bio(text, offsets, probabilities, THRESHOLD), len(windows)
