"""Source-preserving inference subset adapted from transfer_data.py (see NOTICE)."""
LABELS = ("O", "B-SSN", "I-SSN", "B-CREDIT_CARD", "I-CREDIT_CARD",
          "B-BANK_ACCOUNT", "I-BANK_ACCOUNT", "B-PHONE", "I-PHONE", "B-EMAIL", "I-EMAIL")
MAX_TOKENS, OVERLAP = 256, 48


def offsets_for_source(text, offsets):
    mapped, previous = [], -1
    for start, end in offsets:
        if type(start) is not int or type(end) is not int or not 0 <= start <= end <= len(text):
            raise ValueError("Token offset outside unchanged source text")
        if start < end:
            if start < previous:
                raise ValueError("Token offsets are not source ordered")
            previous = start
        while start < end and text[start].isspace():
            start += 1
        while end > start and text[end - 1].isspace():
            end -= 1
        mapped.append((start, end))
    return mapped


def window_tokens(ids, cls, sep):
    """254 content tokens; stride 206; no source or token truncation."""
    capacity = MAX_TOKENS - 2
    windows = []
    for start in range(0, max(1, len(ids)), capacity - OVERLAP):
        stop = min(len(ids), start + capacity)
        windows.append((start, stop, [cls] + ids[start:stop] + [sep]))
        if stop == len(ids):
            break
    return windows


def decode_bio(text, offsets, probabilities, threshold=0.7):
    """Decode once after window-probability averaging; threshold then dedup later."""
    import numpy as np
    mapped = offsets_for_source(text, offsets)
    probabilities = np.asarray(probabilities, dtype=np.float32)
    if (probabilities.shape != (len(mapped), len(LABELS))
            or not np.isfinite(probabilities).all()
            or np.any(probabilities < 0) or np.any(probabilities > 1)
            or not np.allclose(probabilities.sum(axis=1), 1, atol=1e-4, rtol=1e-4)):
        raise ValueError("Expected finite, normalized [tokens,11] probabilities")
    entities, active = [], None

    def close():
        nonlocal active
        if active is not None:
            confidence = float(np.mean(active.pop("selected"), dtype=np.float32))
            if confidence >= threshold:
                entities.append(dict(active, confidence=confidence))
            active = None

    for (start, end), row in zip(mapped, probabilities):
        index = int(np.argmax(row))
        label = LABELS[index]
        if start == end or label == "O":
            close()
            continue
        prefix, kind = label.split("-", 1)
        joinable = (prefix == "I" and active is not None and active["type"] == kind
                    and (start <= active["end"] or text[active["end"]:start].isspace()))
        if joinable:
            active["end"] = max(active["end"], end)
            active["selected"].append(row[index])
        else:
            close()
            active = dict(start=start, end=end, type=kind, selected=[row[index]])
    close()
    return entities
