"""Bounded stdlib HTTP transport; request text and exception values are never logged."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import socket
import threading

from .contract import ContractError, TYPES, completed, failure, validate_request
from .engine import metadata

MAX_BODY_BYTES = 1_048_576
STATIC = Path(__file__).resolve().parent / "static"


class ServiceState:
    def __init__(self, engine=None, pending_metadata=None):
        self.engine = engine
        self.status = "UP" if engine is not None else "STARTING"
        self.pending_metadata = dict(pending_metadata) if pending_metadata is not None else None
        self.inference_lock = threading.Lock()

    def model_metadata(self):
        if self.engine is not None:
            return dict(self.engine.metadata)
        return dict(self.pending_metadata) if self.pending_metadata is not None else metadata()

    def load(self, factory):
        try:
            self.engine = factory()
            self.status = "UP"
        except Exception:
            # Keep health diagnosable without emitting filenames, values, or raw errors.
            self.status = "DOWN"

    def analyze(self, request):
        validate_request(request)
        if self.status != "UP" or self.engine is None:
            raise ContractError("MODEL_UNAVAILABLE", "The inference model is not ready.", 503)
        if not self.inference_lock.acquire(blocking=False):
            raise ContractError("BUSY", "One inference is already in progress; retry later.", 503)
        try:
            findings, windows = self.engine.analyze(request["text"])
            return completed(request, self.model_metadata(), findings, windows,
                             getattr(self.engine, "types", TYPES))
        finally:
            self.inference_lock.release()


def _object(pairs):
    value = {}
    for key, item in pairs:
        if key in value:
            raise ContractError("INVALID_JSON", "Duplicate JSON object keys are not accepted.")
        value[key] = item
    return value


class AnalysisServer(ThreadingHTTPServer):
    daemon_threads = True
    block_on_close = False
    request_queue_size = 16

    def __init__(self, address, state):
        self.state = state
        self.connection_slots = threading.BoundedSemaphore(16)
        super().__init__(address, AnalysisHandler)

    def get_request(self):
        connection, address = super().get_request()
        connection.settimeout(15)
        return connection, address

    def process_request(self, request, client_address):
        if not self.connection_slots.acquire(blocking=False):
            body = json.dumps(failure(None, self.state.model_metadata(), "BUSY",
                                     "The service connection limit is reached.")).encode("utf-8")
            try:
                request.sendall(b"HTTP/1.0 503 Service Unavailable\r\nContent-Type: application/json; charset=utf-8\r\n"
                                + b"Connection: close\r\nContent-Length: " + str(len(body)).encode("ascii")
                                + b"\r\n\r\n" + body)
            except OSError:
                pass
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self.connection_slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.connection_slots.release()

    def handle_error(self, request, client_address):
        # Base implementation prints a traceback. Do not log request-derived errors.
        pass


class AnalysisHandler(BaseHTTPRequestHandler):
    server_version = "LocalDocumentAI/1"
    sys_version = ""

    def log_message(self, format, *args):
        pass

    def send_error(self, code, message=None, explain=None):
        self._json(code, failure(None, self.server.state.model_metadata(),
                                 "HTTP_ERROR", "Unsupported or malformed HTTP request."))

    def _send(self, status, body, content_type):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; frame-ancestors 'none'; base-uri 'none'")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def _json(self, status, value):
        self._send(status, json.dumps(value, ensure_ascii=True, allow_nan=False,
                                      separators=(",", ":")).encode("utf-8"),
                   "application/json; charset=utf-8")

    def do_GET(self):
        if self.path == "/health":
            self._json(200 if self.server.state.status == "UP" else 503,
                       dict(status=self.server.state.status, model=self.server.state.model_metadata()))
        elif self.path in ("/", "/app.js", "/style.css"):
            name, kind = {"/": ("index.html", "text/html"), "/app.js": ("app.js", "text/javascript"),
                          "/style.css": ("style.css", "text/css")}[self.path]
            self._send(200, (STATIC / name).read_bytes(), kind + "; charset=utf-8")
        else:
            self._json(404, failure(None, self.server.state.model_metadata(), "NOT_FOUND", "Route not found."))

    def do_POST(self):
        payload = None
        try:
            if self.path != "/v1/analyze":
                raise ContractError("NOT_FOUND", "Route not found.", 404)
            if self.headers.get("Transfer-Encoding") is not None:
                raise ContractError("INVALID_HTTP", "Transfer-Encoding is not supported.")
            lengths = self.headers.get_all("Content-Length", [])
            if (len(lengths) != 1 or len(lengths[0]) > 10
                    or not lengths[0].isascii() or not lengths[0].isdigit()):
                raise ContractError("INVALID_HTTP", "A single valid Content-Length is required.")
            length = int(lengths[0])
            if not 1 <= length <= MAX_BODY_BYTES:
                raise ContractError("BODY_TOO_LARGE", "JSON request body must be between 1 byte and 1 MiB.", 413)
            if self.headers.get_content_type() != "application/json":
                raise ContractError("INVALID_CONTENT_TYPE", "Content-Type must be application/json.", 415)
            raw = self.rfile.read(length)
            if len(raw) != length:
                raise ContractError("INVALID_HTTP", "Incomplete request body.")
            try:
                payload = json.loads(raw.decode("utf-8", errors="strict"), object_pairs_hook=_object,
                                     parse_constant=lambda _: (_ for _ in ()).throw(ValueError()))
            except (ValueError, UnicodeDecodeError, RecursionError):
                raise ContractError("INVALID_JSON", "A valid UTF-8 JSON object is required.") from None
            result = self.server.state.analyze(payload)
            self._json(200, result)
        except ContractError as error:
            self._json(error.http_status, failure(payload, self.server.state.model_metadata(), error.code, error.message))
        except (socket.timeout, TimeoutError):
            self._json(408, failure(payload, self.server.state.model_metadata(), "REQUEST_TIMEOUT", "Request body timed out."))
        except Exception:
            self._json(500, failure(payload, self.server.state.model_metadata(), "INFERENCE_FAILED", "Inference failed; no complete result is available."))
