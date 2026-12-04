"""Run the independent local document AI service; no training entry point."""
import argparse
import json
from pathlib import Path
import threading

from ai_service.engine import KfEngine
from ai_service.context_engine import ContextEngine, pending_metadata
from ai_service.http_server import AnalysisServer, ServiceState


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", type=Path, help="Local KF-DeBERTa base/tokenizer directory")
    parser.add_argument("--checkpoint", type=Path, help="Registered partial-finetune delta checkpoint")
    parser.add_argument("--context-model", type=Path, help="Local 6-type full-model best/ directory")
    parser.add_argument("--expected-checkpoint-sha256", help="Expected SHA-256 of context model.safetensors")
    parser.add_argument("--device", choices=("auto", "cpu", "cuda"), default="auto")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8060)
    parser.add_argument("--batch-windows", type=int, default=8)
    parser.add_argument("--cpu-threads", type=int, default=4)
    args = parser.parse_args()
    if args.context_model is not None:
        if args.base is not None or args.checkpoint is not None:
            parser.error("--context-model cannot be combined with --base or --checkpoint.")
        if (args.expected_checkpoint_sha256 is None or len(args.expected_checkpoint_sha256) != 64
                or any(ch not in "0123456789abcdef" for ch in args.expected_checkpoint_sha256)):
            parser.error("--context-model requires a lowercase --expected-checkpoint-sha256.")
        if not (args.context_model / "config.json").is_file() or not (args.context_model / "model.safetensors").is_file():
            parser.error("Local context config and model.safetensors must exist.")
    elif args.expected_checkpoint_sha256 is not None:
        parser.error("--expected-checkpoint-sha256 is only used with --context-model.")
    elif (args.base is None or args.checkpoint is None
          or not (args.base / "config.json").is_file() or not args.checkpoint.is_file()):
        parser.error("Local KF base config and checkpoint files must exist, or use --context-model.")
    if args.batch_windows < 1 or args.cpu_threads < 1:
        parser.error("Batch windows and CPU threads must be positive.")
    state = ServiceState(pending_metadata=pending_metadata() if args.context_model is not None else None)
    server = AnalysisServer((args.host, args.port), state)
    factory = (lambda: ContextEngine(args.context_model, args.expected_checkpoint_sha256,
                                     args.device, args.cpu_threads, args.batch_windows)) if args.context_model is not None else (
        lambda: KfEngine(args.base, args.checkpoint, args.device, args.batch_windows, args.cpu_threads))
    worker = threading.Thread(target=state.load,
        args=(factory,),
        name="model-loader", daemon=True)
    worker.start()
    print(json.dumps(dict(event="listening", host=args.host, port=server.server_port,
                          status="STARTING")), flush=True)
    try:
        server.serve_forever(poll_interval=.25)
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
