"""Offline inference for a delivered 13-label contextual PII checkpoint."""
import hashlib
import hmac
from importlib.metadata import version
import json
import math
import os
from pathlib import Path
import re
import shutil
import tempfile
import unicodedata

from .bio import offsets_for_source
from .contract import CONTEXT_TYPES, ContractError
from .engine import sha256_file


LABELS = ("O", "B-NAME", "I-NAME", "B-PHONE", "I-PHONE", "B-EMAIL",
          "I-EMAIL", "B-ADDRESS", "I-ADDRESS", "B-URL", "I-URL",
          "B-RRN", "I-RRN")
CONTENT_OVERLAP = 64
MAX_WINDOWS = 1024
MODEL_IDS = {
    "mbert": ("google-bert/bert-base-multilingual-cased", "bert", "BertForTokenClassification"),
    "xlmr": ("FacebookAI/xlm-roberta-base", "xlm-roberta", "XLMRobertaForTokenClassification"),
    "kobert": ("skt/kobert-base-v1", "bert", "BertForTokenClassification"),
    "klue_bert": ("klue/bert-base", "bert", "BertForTokenClassification"),
}


def pending_metadata():
    """A neutral STARTING/DOWN identity; never identify an unloaded KF model."""
    return dict(modelId="context-pii-v2", revision="not-loaded",
                checkpointSha256="not-loaded", threshold=0.0,
                tokenizerVersion="not-loaded")


def _require(condition, message):
    if not condition:
        raise ValueError(message)


def _read_json(path):
    value = json.loads(Path(path).read_text(encoding="utf-8-sig"))
    _require(isinstance(value, dict), "Context artifact JSON must contain an object")
    return value


def inspect_artifact(folder, expected_sha):
    """Validate the small contract files and fingerprint the local full checkpoint."""
    root = Path(folder).resolve()
    required = ("config.json", "training_metadata.json", "model.safetensors",
                "tokenizer/adapter.json", "tokenizer/special_tokens_map.json",
                "tokenizer/tokenizer_config.json")
    for name in required:
        _require((root / name).is_file(), "Context artifact is incomplete")
    config = _read_json(root / "config.json")
    meta = _read_json(root / "training_metadata.json")
    adapter = _read_json(root / "tokenizer" / "adapter.json")
    key = meta.get("model_key")
    _require(key in MODEL_IDS, "Unsupported context model key")
    model_id, model_type, architecture = MODEL_IDS[key]
    _require(meta.get("model_id") == model_id and config.get("model_type") == model_type
             and config.get("architectures") == [architecture],
             "Context model identity/configuration mismatch")
    revision = meta.get("revision")
    _require(isinstance(revision, str) and re.fullmatch(r"[0-9a-f]{40}", revision) is not None,
             "Context model revision is not a pinned commit")
    _require(meta.get("labels") == list(LABELS)
             and config.get("id2label") == {str(i): label for i, label in enumerate(LABELS)}
             and config.get("label2id") == {label: i for i, label in enumerate(LABELS)},
             "Context model must have the registered 13-label BIO head")
    _require(config.get("dtype") == "float32", "Expected FP32 context checkpoint")
    trial = meta.get("trial")
    _require(isinstance(trial, dict) and trial.get("max_length") == 512
             and isinstance(config.get("max_position_embeddings"), int)
             and config["max_position_embeddings"] >= 512,
             "Context checkpoint maximum length mismatch")
    offset_backend = ("original_sentencepiece_proto" if key == "kobert"
                      else "checkpoint_fast_tokenizer")
    _require(adapter.get("key") == key and adapter.get("model_id") == model_id
             and adapter.get("revision") == revision
             and adapter.get("special_token_layout") == "CLS-X-SEP"
             and adapter.get("token_type_ids") == "all_zero"
             and adapter.get("offset_backend") == offset_backend,
             "Context tokenizer/checkpoint contract mismatch")
    tokenizer_file = "spiece.model" if key == "kobert" else "tokenizer.json"
    _require((root / "tokenizer" / tokenizer_file).is_file(), "Context tokenizer is incomplete")
    files = sorted(path for path in root.rglob("*") if path.is_file())
    _require(all(not path.is_symlink() for path in files), "Context artifact has linked files")
    hashes = {str(path.relative_to(root)): sha256_file(path) for path in files}
    checkpoint_sha = hashes["model.safetensors"]
    _require(isinstance(expected_sha, str) and re.fullmatch(r"[0-9a-f]{64}", expected_sha) is not None
             and hmac.compare_digest(checkpoint_sha, expected_sha),
             "Context checkpoint SHA-256 does not match the registered artifact")
    # The delivered run records a digest over all best/ files. A standalone best/
    # copy is also accepted, with its actual weight SHA reported in every response.
    complete = root.parent / "complete.json"
    if complete.is_file():
        expected = _read_json(complete).get("checkpoint_digest")
        layouts = (hashes, {name.replace("/", "\\"): value for name, value in hashes.items()})
        actuals = {hashlib.sha256(json.dumps(layout, ensure_ascii=False, sort_keys=True).encode()).hexdigest()
                   for layout in layouts}
        _require(expected in actuals, "Context checkpoint differs from its saved run digest")
    return dict(root=root, key=key, model_id=model_id, revision=revision,
                checkpoint_sha=checkpoint_sha, max_length=512)


def _xlnet_preprocess_with_mapping(text, tokenizer):
    """Mirror KoBERT's XLNet tokenizer preprocessing with source code-point offsets."""
    cells = [(ch, i, i + 1) for i, ch in enumerate(text)]
    if tokenizer.remove_space:
        words, i = [], 0
        while i < len(cells):
            while i < len(cells) and cells[i][0].isspace():
                i += 1
            start = i
            while i < len(cells) and not cells[i][0].isspace():
                i += 1
            if start < i:
                words.append(cells[start:i])
        joined = []
        for index, word in enumerate(words):
            if index:
                joined.append((" ", words[index - 1][-1][2], word[0][1]))
            joined.extend(word)
        cells = joined
    quoted, i = [], 0
    while i < len(cells):
        pair = "".join(x[0] for x in cells[i:i + 2])
        if pair in {"``", "''"}:
            quoted.append(('"', cells[i][1], cells[i + 1][2]))
            i += 2
        else:
            quoted.append(cells[i])
            i += 1
    cells = quoted
    if not tokenizer.keep_accents:
        decomposed = []
        for ch, start, end in cells:
            for normalized in unicodedata.normalize("NFKD", ch):
                if not unicodedata.combining(normalized):
                    decomposed.append((normalized, start, end))
        cells = decomposed
    if tokenizer.do_lower_case:
        lowered = []
        for ch, start, end in cells:
            lowered.extend((part, start, end) for part in ch.lower())
        cells = lowered
    processed = "".join(x[0] for x in cells)
    _require(processed == tokenizer.preprocess_text(text),
             "KoBERT tokenizer preprocessing cannot preserve source offsets")
    return processed, [(x[1], x[2]) for x in cells]


def _sentencepiece_proto(sp_model, text):
    try:
        proto = sp_model.encode(text, out_type="immutable_proto")
    except (TypeError, ValueError):
        proto = sp_model.encode(text, return_type="proto")
    return [dict(piece=str(p.piece), id=int(p.id), begin=int(p.begin), end=int(p.end))
            for p in proto.pieces]


def _sentencepiece_char_offsets(text, pieces):
    byte_to_char, byte_pos = {0: 0}, 0
    for index, ch in enumerate(text):
        byte_pos += len(ch.encode("utf-8"))
        byte_to_char[byte_pos] = index + 1
    values = [x[k] for x in pieces for k in ("begin", "end")]
    if all(value in byte_to_char for value in values):
        offsets = [(byte_to_char[x["begin"]], byte_to_char[x["end"]]) for x in pieces]
    else:
        _require(all(0 <= value <= len(text) for value in values),
                 "KoBERT SentencePiece offsets are invalid")
        offsets = [(x["begin"], x["end"]) for x in pieces]
    _require(all(0 <= a <= b <= len(text) for a, b in offsets),
             "KoBERT SentencePiece character offsets are invalid")
    return offsets


def _map_preprocessed_span(offset, mapping, original_length):
    start, end = offset
    if start == end:
        position = mapping[start][0] if start < len(mapping) else original_length
        return position, position
    selected = mapping[start:end]
    _require(selected, "KoBERT token has no source character range")
    return min(x[0] for x in selected), max(x[1] for x in selected)


def _kobert_original_encode(tokenizer, text):
    """Use the original slow SentencePiece IDs and map them to unchanged text."""
    processed, mapping = _xlnet_preprocess_with_mapping(text, tokenizer)
    proto = _sentencepiece_proto(tokenizer.sp_model, processed)
    processed_offsets = _sentencepiece_char_offsets(processed, proto)
    pieces, ids, offsets = [], [], []
    underline = "▁"
    for item, (start, end) in zip(proto, processed_offsets):
        piece = item["piece"]
        if len(piece) > 1 and piece[-1] == "," and piece[-2].isdigit():
            _require(start < end and processed[end - 1] == ",",
                     "KoBERT numeric-comma token cannot be mapped to source")
            content_start = start
            while content_start < end - 1 and processed[content_start].isspace():
                content_start += 1
            prefix = processed[content_start:end - 1]
            sub = _sentencepiece_proto(tokenizer.sp_model, prefix)
            sub_offsets = _sentencepiece_char_offsets(prefix, sub)
            sub_pieces = [x["piece"] for x in sub]
            if piece[0] != underline and sub_pieces and sub_pieces[0].startswith(underline):
                if sub_pieces[0] == underline:
                    sub_pieces, sub_offsets = sub_pieces[1:], sub_offsets[1:]
                else:
                    sub_pieces[0] = sub_pieces[0][1:]
            expected = tokenizer.sp_model.EncodeAsPieces(piece[:-1].replace(underline, ""))
            if piece[0] != underline and expected and expected[0].startswith(underline):
                if expected[0] == underline:
                    expected = expected[1:]
                else:
                    expected[0] = expected[0][1:]
            _require(sub_pieces == expected, "KoBERT numeric-comma token split changed")
            for sub_piece, (a, b) in zip(sub_pieces, sub_offsets):
                pieces.append(sub_piece)
                ids.append(int(tokenizer.sp_model.PieceToId(sub_piece)))
                offsets.append(_map_preprocessed_span((content_start + a, content_start + b),
                                                       mapping, len(text)))
            pieces.append(",")
            ids.append(int(tokenizer.sp_model.PieceToId(",")))
            offsets.append(_map_preprocessed_span((end - 1, end), mapping, len(text)))
        else:
            pieces.append(piece)
            ids.append(item["id"])
            offsets.append(_map_preprocessed_span((start, end), mapping, len(text)))
    reference_tokens = tokenizer.tokenize(text)
    reference_ids = tokenizer.convert_tokens_to_ids(reference_tokens)
    _require(pieces == reference_tokens and ids == reference_ids,
             "KoBERT token IDs differ from the delivered tokenizer")
    return ids, offsets


def _load_kobert_tokenizer(tokenizer_dir, tokenizer_class):
    # Some Windows SentencePiece builds pass non-ASCII paths through an ANSI
    # conversion. Copy only the already validated small tokenizer files to an
    # ASCII temporary path; model weights and request text are never copied.
    if os.name != "nt" or str(tokenizer_dir).isascii():
        return tokenizer_class.from_pretrained(tokenizer_dir, local_files_only=True)
    with tempfile.TemporaryDirectory(prefix="context_tokenizer_") as temp:
        _require(temp.isascii(), "KoBERT tokenizer needs an ASCII temporary path")
        for source in tokenizer_dir.iterdir():
            if source.is_file():
                shutil.copy2(source, Path(temp) / source.name)
        return tokenizer_class.from_pretrained(temp, local_files_only=True)


def _decode(text, offsets, probabilities):
    """Decode argmax BIO and report the mean selected-label softmax, without a cutoff."""
    _require(len(offsets) == len(probabilities), "Token probability count mismatch")
    entities, active = [], None

    def close():
        nonlocal active
        if active is not None:
            entities.append(dict(type=active["type"], start=active["start"], end=active["end"],
                                 confidence=float(active["score_sum"] / active["score_count"])))
            active = None

    for (start, end), row in zip(offsets, probabilities):
        _require(len(row) == len(LABELS) and all(math.isfinite(p) and 0 <= p <= 1 for p in row)
                 and abs(sum(row) - 1.0) <= 1e-4, "Invalid model probabilities")
        index = max(range(len(row)), key=row.__getitem__)
        label = LABELS[index]
        if start == end:
            continue
        if label == "O":
            close()
            continue
        prefix, kind = label.split("-", 1)
        joinable = (prefix == "I" and active is not None and active["type"] == kind
                    and (start <= active["end"] or text[active["end"]:start].isspace()))
        if joinable:
            active["end"] = max(active["end"], end)
            active["score_sum"] += float(row[index])
            active["score_count"] += 1
        else:
            close()
            active = dict(type=kind, start=start, end=end,
                          score_sum=float(row[index]), score_count=1)
    close()
    return entities


def _windows(ids, cls, sep, max_length=512, overlap=CONTENT_OVERLAP,
             max_windows=MAX_WINDOWS):
    """Cover every source token with bounded overlapping CLS/content/SEP windows."""
    capacity = max_length - 2
    _require(capacity > overlap >= 0 and max_windows >= 1, "Invalid context window settings")
    stride = capacity - overlap
    count = 1 if len(ids) <= capacity else 1 + math.ceil((len(ids) - capacity) / stride)
    if count > max_windows:
        raise ContractError("MODEL_INPUT_TOO_LONG",
                            "Context model window limit exceeded; no text was truncated.", 413)
    windows = []
    for start in range(0, max(1, len(ids)), stride):
        stop = min(len(ids), start + capacity)
        windows.append((start, stop, [cls] + ids[start:stop] + [sep]))
        if stop == len(ids):
            break
    _require(len(windows) == count, "Context window count mismatch")
    return windows


class ContextEngine:
    types = CONTEXT_TYPES

    def __init__(self, folder, expected_sha, device="auto", cpu_threads=4, batch_windows=8):
        if (device not in ("auto", "cpu", "cuda") or type(cpu_threads) is not int or cpu_threads < 1
                or type(batch_windows) is not int or batch_windows < 1):
            raise ValueError("Invalid context inference device, CPU thread count, or batch size")
        os.environ["HF_HUB_OFFLINE"] = "1"
        os.environ["TRANSFORMERS_OFFLINE"] = "1"
        os.environ["TOKENIZERS_PARALLELISM"] = "false"
        artifact = inspect_artifact(folder, expected_sha)
        import torch
        from transformers import AutoModelForTokenClassification, AutoTokenizer, XLNetTokenizer

        torch.set_num_threads(cpu_threads)
        self.device = torch.device("cuda" if device == "auto" and torch.cuda.is_available()
                                   else "cpu" if device == "auto" else device)
        if self.device.type == "cuda" and not torch.cuda.is_available():
            raise RuntimeError("CUDA was requested but is unavailable")
        self.key = artifact["key"]
        self.max_length = artifact["max_length"]
        self.batch_windows = batch_windows
        tokenizer_dir = artifact["root"] / "tokenizer"
        if self.key == "kobert":
            tokenizer = _load_kobert_tokenizer(tokenizer_dir, XLNetTokenizer)
            _require(tokenizer.vocab_size == 8002 and tokenizer.pad_token_id == 1,
                     "KoBERT original vocabulary/pad ID mismatch")
        else:
            tokenizer = AutoTokenizer.from_pretrained(tokenizer_dir, local_files_only=True,
                                                       use_fast=True, trust_remote_code=False)
            _require(tokenizer.is_fast, "Source-preserving fast tokenizer is required")
        self.tokenizer = tokenizer
        self.cls, self.sep = tokenizer.cls_token_id, tokenizer.sep_token_id
        _require(all(type(value) is int and value >= 0 for value in
                     (self.cls, self.sep, tokenizer.pad_token_id)),
                 "Context tokenizer special IDs are missing")
        model, loading = AutoModelForTokenClassification.from_pretrained(
            artifact["root"], local_files_only=True, trust_remote_code=False,
            use_safetensors=True, output_loading_info=True, attn_implementation="eager")
        if any(loading.get(name) for name in
               ("missing_keys", "unexpected_keys", "mismatched_keys", "error_msgs")):
            raise ValueError("Context checkpoint weights do not match its configuration")
        self.model = model.to(device=self.device, dtype=torch.float32).eval()
        self.model.requires_grad_(False)
        _require(self.model.config.num_labels == len(LABELS),
                 "Context model loaded with the wrong classification head")
        self.metadata = dict(modelId=artifact["model_id"], revision=artifact["revision"],
                             checkpointSha256=artifact["checkpoint_sha"], threshold=0.0,
                             tokenizerVersion=(type(tokenizer).__name__ + ";transformers=" +
                                               version("transformers") + ";tokenizers=" +
                                               version("tokenizers")))

    def analyze(self, text):
        import numpy as np
        import torch
        if self.key == "kobert":
            ids, raw_offsets = _kobert_original_encode(self.tokenizer, text)
        else:
            encoded = self.tokenizer(text, add_special_tokens=False,
                                     return_offsets_mapping=True, truncation=False)
            ids, raw_offsets = encoded["input_ids"], encoded["offset_mapping"]
        offsets = offsets_for_source(text, raw_offsets)
        _require(len(ids) == len(offsets)
                 and all(type(value) is int and value >= 0 for value in ids),
                 "Context tokenizer returned incompatible IDs/offsets")
        # A completed response may claim full coverage only if every non-space
        # source code point has a tokenizer span. Fail closed on dropped glyphs.
        covered = bytearray(len(text))
        for start, end in offsets:
            covered[start:end] = b"\x01" * (end - start)
        if any(not covered[i] and not ch.isspace() for i, ch in enumerate(text)):
            raise ContractError("TOKENIZATION_INCOMPLETE",
                                "Tokenizer did not cover the supplied text.", 422)
        if not ids:
            return [], 1
        windows = _windows(ids, self.cls, self.sep, self.max_length)
        probabilities = np.zeros((len(ids), len(LABELS)), dtype=np.float32)
        token_coverage = np.zeros(len(ids), dtype=np.int32)
        with torch.inference_mode():
            for first in range(0, len(windows), self.batch_windows):
                batch = windows[first:first + self.batch_windows]
                width = max(len(sequence) for _, _, sequence in batch)
                pad = self.tokenizer.pad_token_id
                input_ids = torch.tensor(
                    [sequence + [pad] * (width - len(sequence)) for _, _, sequence in batch],
                    dtype=torch.long, device=self.device)
                attention_mask = torch.tensor(
                    [[1] * len(sequence) + [0] * (width - len(sequence))
                     for _, _, sequence in batch], dtype=torch.long, device=self.device)
                token_type_ids = torch.zeros_like(input_ids)
                output = self.model(input_ids=input_ids, attention_mask=attention_mask,
                                    token_type_ids=token_type_ids)
                logits = output.logits
                _require(tuple(logits.shape) == (len(batch), width, len(LABELS))
                         and bool(torch.isfinite(logits).all()), "Invalid context model logits")
                values = logits.float().softmax(-1).cpu().numpy()
                for position, (start, stop, _) in enumerate(batch):
                    probabilities[start:stop] += values[position, 1:1 + stop - start]
                    token_coverage[start:stop] += 1
        _require(bool((token_coverage > 0).all()), "Uncovered context source token")
        np.divide(probabilities, token_coverage[:, None], out=probabilities)
        return _decode(text, offsets, probabilities), len(windows)
