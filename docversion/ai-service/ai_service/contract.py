"""Version 1 wire contract. No model or research-package dependency."""
import hashlib
import math
import re

SCHEMA_VERSION = "1"
MAX_CHARACTERS = 50_000
TYPES = frozenset(("SSN", "CREDIT_CARD", "BANK_ACCOUNT", "PHONE", "EMAIL"))
CONTEXT_TYPES = frozenset(("NAME", "PHONE", "EMAIL", "ADDRESS", "URL", "RRN"))
FIELDS = frozenset(("schemaVersion", "requestId", "contentId", "textSha256", "text", "scope"))


class ContractError(ValueError):
    def __init__(self, code, message, http_status=400):
        super().__init__(message)
        self.code, self.message, self.http_status = code, message, http_status


def validate_request(value):
    if not isinstance(value, dict) or set(value) != FIELDS:
        raise ContractError("INVALID_REQUEST", "Exactly the six version-1 request fields are required.")
    if value["schemaVersion"] != SCHEMA_VERSION:
        raise ContractError("UNSUPPORTED_SCHEMA", "schemaVersion must be '1'.")
    for key in ("requestId", "contentId"):
        if not isinstance(value[key], str) or not 1 <= len(value[key]) <= 256:
            raise ContractError("INVALID_REQUEST", key + " must be a nonempty string of at most 256 characters.")
    text = value["text"]
    if not isinstance(text, str):
        raise ContractError("INVALID_REQUEST", "text must be a string.")
    if len(text) > MAX_CHARACTERS:
        raise ContractError("TEXT_TOO_LONG", "text exceeds the 50000-code-point limit; no text was truncated.", 413)
    if value["scope"] not in ("FULL", "DELTA"):
        raise ContractError("INVALID_SCOPE", "scope must be FULL or DELTA.")
    sha = value["textSha256"]
    if not isinstance(sha, str) or re.fullmatch(r"[0-9a-f]{64}", sha) is None:
        raise ContractError("INVALID_HASH", "textSha256 must be a lowercase SHA-256 hex string.")
    try:
        actual = hashlib.sha256(text.encode("utf-8", errors="strict")).hexdigest()
    except UnicodeEncodeError:
        raise ContractError("INVALID_UNICODE", "text contains an unpaired surrogate.") from None
    if actual != sha:
        raise ContractError("HASH_MISMATCH", "textSha256 does not match the exact UTF-8 text.")
    return value


def _base(request, model):
    request = request if isinstance(request, dict) else {}
    return dict(schemaVersion=SCHEMA_VERSION,
                requestId=request.get("requestId") if isinstance(request.get("requestId"), str) else None,
                textSha256=request.get("textSha256") if isinstance(request.get("textSha256"), str) else None,
                status="FAILED", coordinateSystem="UNICODE_CODE_POINT",
                coverage=dict(complete=False, processedCharacters=0,
                              totalCharacters=len(request["text"]) if isinstance(request.get("text"), str) else 0,
                              windows=0), model=dict(model), findings=[], error=None)


def failure(request, model, code, message):
    result = _base(request, model)
    result["error"] = dict(code=code, message=message)
    return result


def completed(request, model, findings, windows, allowed_types=TYPES):
    """Keep only exact typed duplicates; do not merge overlapping predictions."""
    if type(windows) is not int or windows < 1:
        raise ValueError("Invalid inference window count")
    unique = {}
    for finding in findings:
        if not isinstance(finding, dict) or set(finding) != {"type", "start", "end", "confidence"}:
            raise ValueError("Unexpected finding schema")
        kind, start, end, confidence = (finding[k] for k in ("type", "start", "end", "confidence"))
        if (kind not in allowed_types or type(start) is not int or type(end) is not int
                or not 0 <= start < end <= len(request["text"])
                or isinstance(confidence, bool) or not isinstance(confidence, (float, int))
                or not math.isfinite(confidence) or not 0 <= confidence <= 1):
            raise ValueError("Invalid finding or source offset")
        unique.setdefault((start, end, kind), dict(finding))
    result = _base(request, model)
    result.update(status="COMPLETED", findings=list(unique.values()))
    # Coverage concerns the supplied input. DELTA is not a whole-document verdict.
    result["coverage"].update(complete=True,
                              processedCharacters=len(request["text"]), windows=windows)
    return result
