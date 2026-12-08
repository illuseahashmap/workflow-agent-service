"""Authenticated read-only checkpoint history; no graph invocation or replay."""

import hmac
import json
import os
import re
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

from langgraph.checkpoint.postgres import PostgresSaver

from .contracts import fingerprint
from .postgres import _connect

# Explicit projection: never expose execution sessions, binding or arbitrary metadata.
FIELDS = {
    "status",
    "model_calls",
    "tool_calls",
    "read_calls",
    "receipt_refs",
    "tool_queue",
    "candidate_ref",
    "validation_ref",
    "route_receipt_ref",
    "plan_receipt_ref",
    "plan_revision",
    "memory_ref",
    "read_ref",
    "memory_enabled",
    "correction_id",
    "pending",
    "waiting",
    "context_resume",
    "kind",
    "operation_id",
    "ordinal",
    "tool_code",
    "arguments_ref",
    "arguments_digest",
    "wait_id",
    "not_before_epoch_ms",
    "reason",
    "reason_code",
    "reference",
    "input_ref",
    "subject_ref",
    "context_ref",
    "input_refs",
    "tool",
}


def safe_state(value, depth=0):
    if depth > 8:
        return "[depth limited]"
    if isinstance(value, dict):
        return {k: safe_state(v, depth + 1) for k, v in value.items() if k in FIELDS}
    if isinstance(value, (tuple, list)):
        return [safe_state(v, depth + 1) for v in value]
    if isinstance(value, str):
        return value
    if value is None or isinstance(value, (int, float, bool)):
        return value
    return "[internal value]"


def history_page(saver, tenant, run_id, before=None, limit=20):
    if not re.fullmatch(r"[A-Za-z0-9_./:-]{1,256}", tenant) or run_id <= 0:
        raise ValueError("invalid identity")
    if not 1 <= limit <= 50 or (before and not re.fullmatch(r"[a-f0-9-]{36}", before)):
        raise ValueError("invalid pagination")
    # This artifact has one root graph. Do not accept a client-supplied thread ID.
    config = {
        "configurable": {
            "thread_id": fingerprint(["workflow-agent", tenant, run_id]),
            "checkpoint_ns": "",
        }
    }
    cursor = {"configurable": {"checkpoint_id": before}} if before else None
    records = list(saver.list(config, before=cursor, limit=limit + 1))
    items = []
    for record in records[:limit]:
        cp = record.checkpoint
        state = safe_state(cp.get("channel_values", {}))
        encoded = json.dumps(state, ensure_ascii=False)
        items.append(
            {
                "checkpointId": cp["id"],
                "parentCheckpointId": (record.parent_config or {})
                .get("configurable", {})
                .get("checkpoint_id"),
                "createdAt": cp.get("ts"),
                "step": record.metadata.get("step"),
                "source": record.metadata.get("source"),
                "status": state.get("status"),
                "stateJson": encoded[:32768],
                "truncated": len(encoded) > 32768,
                "nodes": list((record.metadata.get("writes") or {}).keys()),
                "nextNodes": [
                    k.removeprefix("branch:to:")
                    for k in cp.get("channel_values", {})
                    if k.startswith("branch:to:")
                ],
                "pendingTasks": [
                    {"taskId": task, "channel": channel}
                    for task, channel, _ in (record.pending_writes or [])
                ],
            }
        )
    return {
        "items": items,
        "nextCursor": items[-1]["checkpointId"] if len(records) > limit else None,
        "order": "NEWEST_FIRST",
    }


def read_history(dsn, tenant, run_id, before, limit):
    # No advisory execution lock: a history read must never block graph progress.
    with _connect(dsn) as conn:
        conn.execute("SET default_transaction_read_only = on")
        return history_page(PostgresSaver(conn), tenant, run_id, before, limit)


def create_server(address, token, reader):
    if len(token) < 32:
        raise ValueError("history token must contain at least 32 characters")

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass  # Never log query identities or authentication headers.

        def do_GET(self):
            self.connection.settimeout(10)
            if not hmac.compare_digest(self.headers.get("Authorization", ""), "Bearer " + token):
                self.respond(401, {"code": "UNAUTHORIZED"})
                return
            url = urlsplit(self.path)
            if url.path != "/checkpoints":
                self.respond(404, {"code": "NOT_FOUND"})
                return
            try:
                args = parse_qs(url.query, strict_parsing=True)
                if any(len(v) != 1 for v in args.values()):
                    raise ValueError("duplicate query")
                data = reader(
                    args["tenant"][0],
                    int(args["runId"][0]),
                    args.get("before", [None])[0],
                    int(args.get("limit", ["20"])[0]),
                )
                self.respond(200, data)
            except (ValueError, KeyError):
                self.respond(400, {"code": "BAD_REQUEST"})
            except Exception:
                self.respond(503, {"code": "CHECKPOINT_HISTORY_UNAVAILABLE"})

        def respond(self, status, body):
            data = json.dumps(body, ensure_ascii=False).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    return ThreadingHTTPServer(address, Handler)


def start_history_server():
    port = os.environ.get("GRAPH_HISTORY_PORT")
    if not port:
        return None
    dsn = os.environ["GRAPH_HISTORY_DSN"]
    server = create_server(
        (os.environ.get("GRAPH_HISTORY_HOST", "127.0.0.1"), int(port)),
        os.environ["GRAPH_HISTORY_TOKEN"],
        lambda *args: read_history(dsn, *args),
    )
    threading.Thread(target=server.serve_forever, name="checkpoint-history", daemon=True).start()
    return server
