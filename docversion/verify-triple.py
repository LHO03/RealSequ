"""Opt-in live smoke check against local demo servers; creates synthetic versions.

Uses only the Python standard library. Reports identifiers and counts, never
document text, credentials, or unmasked entity values. No model training occurs.
"""
import argparse
import hashlib
import http.cookiejar
import json
from pathlib import Path
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid


CONTEXT_MODEL_ID = "google-bert/bert-base-multilingual-cased"
CONTEXT_CHECKPOINT_SHA256 = "042d4e83def8a7ecfe871f7ddad1dc0b29aca4261de9a2bd0837462534e05f53"
CONTEXT_TYPES = {"NAME", "PHONE", "EMAIL", "ADDRESS", "URL", "RRN"}
SYNTHETIC_TEXT = ("Classroom-only worksheet: these examples are fictional.\n"
                  "Example phone: 010-6315-7429\nActual payment authorization:\n"
                  "Applicant: 김가온\nCard number: 5555-5555-5555-4444\n"
                  "Restricted reimbursement form for a single claimant.\n"
                  "Claimant remittance account (Harbor Bank):\n\n \n\n"
                  "321-604-880011\nFinance office phone: 02-3814-7265")
SYNTHETIC_VALUES = ("김가온", "010-6315-7429", "5555-5555-5555-4444",
                    "321-604-880011", "02-3814-7265")


class Client:
    def __init__(self, base):
        self.base = base.rstrip("/")
        self.http = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def call(self, path, body=None, content_type="application/json", method=None, expected=200):
        if isinstance(body, dict):
            body = json.dumps(body, ensure_ascii=False).encode("utf-8")
        request = urllib.request.Request(self.base + path, data=body, method=method,
                                         headers={"Content-Type": content_type})
        try:
            response = self.http.open(request, timeout=120)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            raw = response.read()
            accepted = expected if isinstance(expected, tuple) else (expected,)
            assert response.status in accepted, f"{path}: HTTP {response.status}, expected {expected}"
            return json.loads(raw) if raw and "json" in response.headers.get("Content-Type", "") else raw

    def login(self, user):
        form = urllib.parse.urlencode({"username": user, "password": user + "123"}).encode()
        assert self.call("/api/auth/login", form, "application/x-www-form-urlencoded")["ok"]

    def upload(self, path, text):
        boundary = "triple-" + uuid.uuid4().hex
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; '
                'filename="synthetic.txt"\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n').encode()
        body += text.encode("utf-8") + f"\r\n--{boundary}--\r\n".encode()
        return self.call(path, body, "multipart/form-data; boundary=" + boundary)


def poll_scan(client, path, previous_run=None):
    deadline = time.monotonic() + 100
    while time.monotonic() < deadline:
        result = client.call(path, expected=(200, 404))
        if result.get("status") == "COMPLETED" and result.get("runId") != previous_run:
            return result
        assert result.get("status") != "FAILED", "Background inspection failed"
        time.sleep(1)
    raise AssertionError("Background inspection did not complete within 100 seconds")


def check_context_result(result, model, source_text=None, card_account=False):
    """Check service integration and masking without grading model predictions."""
    assert result["status"] == "COMPLETED"
    assert result["decisionSource"] == "AI_AND_RULE"
    assert result["decisionPolicy"] == "CONTEXT_AI_CARD_ACCOUNT_RULE_V1"
    assert result["coordinateSystem"] == "UTF16_CODE_UNIT"
    assert result["cardAccountRuleCoverage"] == "COMPLETE"
    assert result["ai"]["status"] == "COMPLETED"
    assert result["rule"]["status"] == "COMPLETED"
    assert result["ai"]["coordinateSystem"] == "UNICODE_CODE_POINT"
    assert result["ai"]["model"] == model
    coverage = result["ai"]["coverage"]
    assert coverage["complete"] is True
    assert coverage["totalCharacters"] == coverage["processedCharacters"] > 0
    assert isinstance(coverage["windows"], int) and coverage["windows"] >= 1
    if source_text is not None:
        assert result["textSha256"] == hashlib.sha256(source_text.encode("utf-8")).hexdigest()
        assert coverage["totalCharacters"] == len(source_text)
    for finding in result["ai"]["findings"]:
        assert finding["type"] in CONTEXT_TYPES
        assert 0 <= finding["start"] < finding["end"] <= coverage["totalCharacters"]
        assert isinstance(finding["confidence"], (int, float))
        assert 0 <= finding["confidence"] <= 1
        assert finding["masked"] and set(finding["masked"]) == {"*"}
    primary_types = set()
    for finding in result["findings"]:
        primary_types.add(finding["patternName"])
        masked = finding["maskedValue"]
        assert masked and "*" in masked
        if finding["patternName"] not in {"CREDIT_CARD", "BANK_ACCOUNT"}:
            assert set(masked) == {"*"}
        offset = finding.get("offset", finding.get("matchOffset"))
        length = finding.get("length", finding.get("matchLength"))
        assert isinstance(offset, int) and offset >= 0
        assert isinstance(length, int) and length > 0
    if card_account:
        assert {"CREDIT_CARD", "BANK_ACCOUNT"} <= primary_types
        assert result["verdict"] == "SENSITIVE"
    serialized = json.dumps(result, ensure_ascii=False)
    assert all(value not in serialized for value in SYNTHETIC_VALUES)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--mode", choices=("triple", "ai-only", "rule-only", "disabled", "ai-failure"), default="triple")
    parser.add_argument("--model-mode", choices=("context", "legacy"), default="context")
    parser.add_argument("--expected-model-id", default=CONTEXT_MODEL_ID)
    parser.add_argument("--expected-checkpoint-sha256", default=CONTEXT_CHECKPOINT_SHA256)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.model_mode == "context":
        fixture_id, text = "synthetic_context_card_account", SYNTHETIC_TEXT
    else:
        root = Path(__file__).resolve().parents[1]
        dataset = root / "experiments/dlp_multilingual_20261008/generated/candidate_seed20261015_v2/test.jsonl"
        fixture_id = "bereavement_support_duplicate_claim.case00000.KOR"
        with dataset.open(encoding="utf-8") as stream:
            fixture = next(row for row in map(json.loads, stream) if row["id"] == fixture_id)
        text = fixture["text"]
    checks = []
    client = Client(args.base_url)
    client.call("/api/inspect", {"text": text}, expected=401)
    checks.append("anonymous inspection denied")
    client.login("alice")
    modules = client.call("/api/modules")
    expected_modules = {"dlp": args.mode in ("triple", "rule-only", "ai-failure"),
                        "ai": args.mode in ("triple", "ai-only", "ai-failure"),
                        "versioning": args.mode in ("triple", "disabled")}
    assert modules["modules"] == expected_modules, modules["modules"]
    expected_requirements = (["6.1", "5.5"] if expected_modules["dlp"] else ["6.1"]) if expected_modules["ai"] else []
    assert modules["implementedAiRequirements"] == expected_requirements
    assert modules["aiService"]["status"] == ("DOWN" if args.mode == "ai-failure" else "UP" if expected_modules["ai"] else "NOT_USED")
    context_model = None
    if args.model_mode == "context" and expected_modules["ai"] and args.mode != "ai-failure":
        context_model = modules["aiService"]["model"]
        assert context_model["modelId"] == args.expected_model_id
        assert context_model["checkpointSha256"] == args.expected_checkpoint_sha256
        assert context_model["revision"] and context_model["threshold"] == 0.0
        assert modules["decisionPolicy"] == "CONTEXT_AI_CARD_ACCOUNT_RULE_V1"
        assert modules["decisionMode"] == ("AI_CONTEXT_ONLY" if args.mode == "ai-only" else "AI_AND_RULE")
    checks.append("selected modules reflected")
    if args.mode == "disabled":
        assert modules["decisionMode"] == modules["decisionPolicy"] == "NOT_USED"
        client.call("/api/inspect", {"text": text}, expected=503)
        created = client.upload("/api/documents?" + urllib.parse.urlencode({"path": "/ai-smoke/" + uuid.uuid4().hex + ".txt"}), text)
        client.call(f'/api/documents/{created["fileId"]}/versions/{created["versionId"]}/dlp/rescan',
                    b"", method="POST", expected=503)
        checks.append("disabled inspection rejected")
        result = {}
    else:
        result = client.call("/api/inspect", {"text": text})
        assert result["textSha256"] == hashlib.sha256(text.encode()).hexdigest()
        assert result["coordinateSystem"] == "UTF16_CODE_UNIT"
        client.call("/api/inspect", {"text": "가" * 50001}, expected=400)
        client.call("/api/inspect", {"text": " "}, expected=400)
        checks.append("full input hash and input bounds")
        if args.mode == "rule-only":
            assert result["decisionSource"] == "RULE"
            assert result["ai"]["status"] == "NOT_USED"
            assert result["rule"]["status"] == "COMPLETED"
        elif args.mode == "ai-failure":
            assert result["decisionSource"] == ("AI_UNAVAILABLE" if args.model_mode == "context" else "AI")
            assert result["verdict"] == "UNDETERMINED"
            assert result["ai"]["status"] == "FAILED"
            assert result["rule"]["status"] == "COMPLETED"
            checks.append("AI failure holds primary verdict despite rule result")
        else:
            if args.model_mode == "context" and args.mode == "triple":
                check_context_result(result, context_model, text, card_account=True)
                checks.append("context model identity, coverage, card/account rules and masking")
            elif args.model_mode == "context":
                assert result["decisionSource"] == "AI_CONTEXT_ONLY"
                assert result["decisionPolicy"] == "CONTEXT_AI_CARD_ACCOUNT_RULE_V1"
                assert result["ai"]["status"] == "COMPLETED"
                assert result["ai"]["model"] == context_model
                assert result["ai"]["coverage"]["complete"]
                assert result["rule"]["status"] == "NOT_USED"
                checks.append("context-only model identity and coverage")
            else:
                assert result["decisionSource"] == "AI"
                assert result["decisionPolicy"] == "AI_ANY_ENTITY_V1"
                assert result["verdict"] == "SENSITIVE"
                assert result["ai"]["status"] == "COMPLETED"
                assert result["ai"]["coverage"]["complete"]
                assert result["ai"]["coordinateSystem"] == "UNICODE_CODE_POINT"
                assert result["ai"]["model"]["threshold"] == .7
                assert len(result["ai"]["findings"]) == 3
                assert result["rule"]["status"] == ("NOT_USED" if args.mode == "ai-only" else "COMPLETED")
                for finding in result["ai"]["findings"]:
                    assert .7 <= finding["confidence"] <= 1
                    assert set(finding["masked"]) == {"*"}
                    assert text[finding["start"]:finding["end"]] not in json.dumps(result, ensure_ascii=False)
                checks.append("AI metadata, confidence, offsets and full masking")
            neutral = client.call("/api/inspect", {"text": "이번 주 회의는 제품 개발 일정과 품질 점검 계획을 논의합니다."})
            if args.model_mode == "context":
                assert neutral["ai"]["coverage"]["complete"]
                assert neutral["ai"]["model"] == context_model
                checks.append("second input covered without prediction-count assertion")
            else:
                assert neutral["verdict"] == "NOT_SENSITIVE" and neutral["ai"]["coverage"]["complete"]
                checks.append("complete neutral input has no target entities")
        saved = client.call("/api/ai/analyses/" + result["runId"])
        assert saved["runId"] == result["runId"] and saved["textSha256"] == result["textSha256"]
        if args.model_mode == "context":
            assert saved == result
        bob = Client(args.base_url)
        bob.login("bob")
        bob.call("/api/ai/analyses/" + result["runId"], expected=404)
        checks.append("immutable direct result and owner access")
    if not expected_modules["versioning"]:
        client.call("/api/documents/unused/versions", expected=404)
        checks.append("9.x routes absent when disabled")
    document = None
    if args.mode == "triple":
        created = client.upload("/api/documents?" + urllib.parse.urlencode({"path": "/ai-smoke/" + uuid.uuid4().hex + ".txt"}), text)
        document = {key: created[key] for key in ("fileId", "versionId")}
        prefix = f'/api/documents/{created["fileId"]}/versions/'
        scan_path = prefix + created["versionId"] + "/dlp"
        full = poll_scan(client, scan_path)
        bob.call(scan_path, expected=403)
        client.call(scan_path + "?scope=INVALID", expected=400)
        if args.model_mode == "context":
            check_context_result(full, context_model, text, card_account=True)
        else:
            assert full["decisionSource"] == "AI" and full["verdict"] == "SENSITIVE"
            assert full["ai"]["status"] == "COMPLETED" and full["rule"]["status"] == "COMPLETED"
            assert full["ai"]["model"] == result["ai"]["model"]
        checks.append("upload to full AI inspection and separate rule comparison")
        checks.append("version access and scope validation")
        client.call(scan_path + "/rescan", b"", method="POST", expected=202)
        rerun = poll_scan(client, scan_path, full["runId"])
        if args.model_mode == "context":
            check_context_result(rerun, context_model, text, card_account=True)
        history = client.call(scan_path + "/runs")
        assert len(history) == 2 and rerun["runId"] != full["runId"]
        assert {row["runId"] for row in history} == {full["runId"], rerun["runId"]}
        checks.append("rescan preserves two distinct execution records")
        modified = client.upload(prefix.rstrip("/"), text + "\n추가 연락 이메일: sample@example.invalid\n")
        second = poll_scan(client, prefix + modified["versionId"] + "/dlp")
        delta = poll_scan(client, prefix + modified["versionId"] + "/dlp?scope=DELTA")
        assert second["scope"] == "FULL" and delta["scope"] == "DELTA"
        if args.model_mode == "context":
            check_context_result(second, context_model, text + "\n추가 연락 이메일: sample@example.invalid\n", card_account=True)
            check_context_result(delta, context_model)
        else:
            assert second["ai"]["coverage"]["complete"] and delta["ai"]["coverage"]["complete"]
        assert delta["textSha256"] != second["textSha256"]
        checks.append("modified version full and delta inputs remain distinct")
    receipt = {"status": "PASS", "mode": args.mode, "modelMode": args.model_mode, "baseUrl": args.base_url,
               "fixtureId": fixture_id, "checks": checks, "document": document,
               "model": result.get("ai", {}).get("model"), "parameterUpdates": 0}
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(receipt, ensure_ascii=True))


if __name__ == "__main__":
    main()
