"""Opt-in local inference parity check. Reads one saved fixture; never trains.

The fixture/expected files are test inputs only, not runtime imports. No source
text or unmasked finding value is printed or written to the verification report.
"""
import argparse
import hashlib
import http.client
import json
from pathlib import Path
import threading
import time

from ai_service.engine import KfEngine
from ai_service.http_server import AnalysisServer, ServiceState


def read_jsonl(path):
    with path.open(encoding="utf-8") as stream:
        for line in stream:
            if line.strip():
                yield json.loads(line)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", type=Path, required=True)
    parser.add_argument("--checkpoint", type=Path, required=True)
    parser.add_argument("--dataset", type=Path, required=True)
    parser.add_argument("--expected", type=Path, required=True)
    parser.add_argument("--fixture-id", help="Optional exact saved document ID (for a long-document check)")
    parser.add_argument("--device", choices=("cpu", "cuda", "auto"), default="auto")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    # Pick the first previously completed, nonempty saved result. No gold is
    # consulted to choose a favourable model output, threshold, or policy.
    expected = next(row for row in read_jsonl(args.expected)
                    if row.get("status") == "completed" and row.get("entities")
                    and (args.fixture_id is None or row["id"] == args.fixture_id))
    fixture = next(row for row in read_jsonl(args.dataset) if row["id"] == expected["id"])
    text = fixture["text"]
    started = time.perf_counter()
    engine = KfEngine(args.base, args.checkpoint, args.device)
    state = ServiceState(engine)
    server = AnalysisServer(("127.0.0.1", 0), state)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        payload = dict(schemaVersion="1", requestId="verification-1", contentId=fixture["id"],
                       textSha256=hashlib.sha256(text.encode("utf-8")).hexdigest(), text=text, scope="FULL")
        connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=180)
        connection.request("POST", "/v1/analyze", body=json.dumps(payload).encode("utf-8"),
                           headers={"Content-Type": "application/json"})
        response = connection.getresponse()
        result = json.loads(response.read())
        connection.close()
        assert response.status == 200 and result["status"] == "COMPLETED"
        assert result["coverage"]["complete"] and result["coverage"]["processedCharacters"] == len(text)
        assert result["coverage"]["windows"] == expected["windows"]
        actual = {(e["start"], e["end"], e["type"]): e["confidence"] for e in result["findings"]}
        prior = {(e["start"], e["end"], e["label"]): e["confidence"] for e in expected["entities"]}
        assert actual.keys() == prior.keys(), "Typed source boundaries differ from the saved inference result"
        maximum_error = max((abs(actual[key] - prior[key]) for key in actual), default=0)
        assert maximum_error < 1e-5, "Entity confidence differs from the saved inference result"
        assert all(not parameter.requires_grad for module in (engine.backbone, engine.head)
                   for parameter in module.parameters())
        # Empty and supplementary-plane/combining characters are also accepted
        # without source normalization, through the real tokenizer/encoder.
        extra = []
        for sample in ("", "\U0001f642 Cafe\u0301\n\uc5c5\ubb34 \uba54\ubaa8\u00a0\uc644\ub8cc\u200b"):
            findings, windows = engine.analyze(sample)
            assert all(0 <= e["start"] < e["end"] <= len(sample) for e in findings)
            extra.append(dict(characters=len(sample), windows=windows, findings=len(findings)))
        report = dict(status="PASS", device=str(engine.device), fixtureId=fixture["id"],
                      fixtureTextSha256=payload["textSha256"], characters=len(text),
                      windows=result["coverage"]["windows"], findings=len(actual),
                      exactTypedOffsetsMatch=True, maxConfidenceAbsoluteDifference=maximum_error,
                      trainableParameters=0, parameterUpdates=0, extraInputs=extra,
                      elapsedSeconds=time.perf_counter() - started, model=engine.metadata)
        if args.output:
            args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(report, ensure_ascii=True))
    finally:
        server.shutdown()
        server.server_close()
        thread.join(3)


if __name__ == "__main__":
    main()
