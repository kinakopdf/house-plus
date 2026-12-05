#!/usr/bin/env python3
"""House-Link relay (kit version).

Two faces:
  - Muse side  (/agent/v1/*)  : Bearer token from token.txt
  - Device side (/device/v1/*) : Bearer token from device-token.txt

Muse enqueues commands; the phone app receives them, executes them in
its WebView, and posts results back. The device normally holds a WebSocket
(/device/v1/ws) open and commands are pushed over it; the original HTTP
long-poll (/device/v1/poll) stays as a fallback. In-memory only; restart
clears state. Standard library only.

Hardening (2026-12-05 audit fixes):
  - Token comparison uses hmac.compare_digest.
  - Repeated auth failures from one source IP are rate-limited (429).
  - Size caps on the command queue, stored results, request bodies and
    WebSocket frames.
  - /agent/v1/title refuses to fetch loopback / private / link-local /
    reserved addresses (SSRF guard), including redirect targets.
"""
import base64
import hashlib
import hmac
import ipaddress
import json
import os
import socket
import struct
import threading
import time
import urllib.error
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

HERE = os.path.dirname(os.path.abspath(__file__))


def read_token(name):
    with open(os.path.join(HERE, name)) as f:
        return f.read().strip()


AGENT_TOKEN = read_token("token.txt")
DEVICE_TOKEN = read_token("device-token.txt")

_lock = threading.Lock()
_cond = threading.Condition(_lock)
_queue = []          # list of command dicts waiting for the device
_results = {}        # id -> {"status": ..., "data": ...}
MAX_RESULT_AGE = 7200  # seconds (results must survive phone-side delays)

# Size caps
MAX_QUEUE = 100            # pending commands
MAX_RESULTS = 200          # stored result entries (oldest dropped first)
MAX_BODY = 10_000_000      # request body bytes (screenshots are base64 JPEGs)
MAX_WS_FRAME = 10_000_000  # single WebSocket message bytes

# Auth-failure rate limit (loose on purpose: normal app reconnects and
# polling with a valid token never trip it)
FAIL_WINDOW = 300     # count failures within 5 minutes
FAIL_LIMIT = 10       # ... 10 failures ...
BLOCK_SECONDS = 600   # ... block the source IP for 10 minutes (429)
_fail_lock = threading.Lock()
_auth_failures = {}   # ip -> [timestamps]
_auth_blocked = {}    # ip -> blocked-until timestamp


def _trim_results_locked():
    """Caller must hold _lock. Drops expired results, then the oldest
    ones beyond MAX_RESULTS."""
    now = time.time()
    for k in [k for k, v in _results.items() if now - v["ts"] > MAX_RESULT_AGE]:
        del _results[k]
    excess = len(_results) - MAX_RESULTS
    if excess > 0:
        oldest = sorted(_results.items(), key=lambda kv: kv[1]["ts"])[:excess]
        for k, _v in oldest:
            del _results[k]


def cleanup():
    with _lock:
        _trim_results_locked()


def store_result(body):
    cid = body.get("id", "")
    with _lock:
        # Store even if the queued entry was cleaned up meanwhile:
        # the result slip must not be lost.
        _results[cid] = {
            "status": "done" if body.get("ok") else "error",
            "data": body.get("data"),
            "ts": time.time(),
        }
        _trim_results_locked()


# ---------------- SSRF guard for /agent/v1/title ----------------

class _ForbiddenHost(Exception):
    pass


def _validate_public_url(url):
    """Returns None if the URL may be fetched, else an error string.
    Only http/https, and every address the host resolves to must be a
    public (routable) address."""
    try:
        u = urlparse(url)
    except Exception:
        return "bad url"
    if u.scheme not in ("http", "https"):
        return "only http/https allowed"
    host = u.hostname
    if not host:
        return "host required"
    try:
        infos = socket.getaddrinfo(host, None, proto=socket.IPPROTO_TCP)
    except Exception as e:
        return "cannot resolve host: %s" % e
    if not infos:
        return "cannot resolve host"
    for info in infos:
        ip_str = info[4][0]
        try:
            ip = ipaddress.ip_address(ip_str)
        except ValueError:
            return "bad address: %s" % ip_str
        if (ip.is_loopback or ip.is_private or ip.is_link_local
                or ip.is_reserved or ip.is_multicast or ip.is_unspecified):
            return "forbidden address: %s" % ip_str
    return None


class _SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Validates every redirect target with the same SSRF rules."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        err = _validate_public_url(newurl)
        if err:
            raise _ForbiddenHost("redirect blocked: %s" % err)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


# ---------------- WebSocket (RFC 6455, minimal) ----------------

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
_ws_lock = threading.Lock()
_ws_conn = None      # the one active device WsConn, if any


class WsConn:
    """One device WebSocket connection. send_* is thread-safe."""

    def __init__(self, sock):
        self.sock = sock
        self.send_lock = threading.Lock()
        self.alive = True

    def send_frame(self, opcode, payload):
        header = bytearray([0x80 | opcode])
        n = len(payload)
        if n < 126:
            header.append(n)
        elif n < 65536:
            header.append(126)
            header += struct.pack(">H", n)
        else:
            header.append(127)
            header += struct.pack(">Q", n)
        with self.send_lock:
            self.sock.sendall(bytes(header) + payload)

    def send_text(self, text):
        self.send_frame(0x1, text.encode())

    def close(self):
        self.alive = False
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except Exception:
            pass
        try:
            self.sock.close()
        except Exception:
            pass


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _json(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _client_ip(self):
        # Behind Caddy (the only way in), the real client is the last
        # X-Forwarded-For entry, appended by Caddy itself.
        xff = self.headers.get("X-Forwarded-For", "")
        if xff:
            return xff.split(",")[-1].strip()
        return self.client_address[0]

    def _auth(self, token):
        return hmac.compare_digest(
            self.headers.get("Authorization", ""), "Bearer " + token)

    def _is_blocked(self, ip):
        now = time.time()
        with _fail_lock:
            until = _auth_blocked.get(ip)
            if until and until > now:
                return True
            if until:
                del _auth_blocked[ip]
            return False

    def _note_auth_failure(self, ip):
        now = time.time()
        with _fail_lock:
            lst = [t for t in _auth_failures.get(ip, [])
                   if now - t < FAIL_WINDOW]
            lst.append(now)
            if len(lst) >= FAIL_LIMIT:
                _auth_blocked[ip] = now + BLOCK_SECONDS
                _auth_failures.pop(ip, None)
            else:
                _auth_failures[ip] = lst

    def _note_auth_success(self, ip):
        with _fail_lock:
            _auth_failures.pop(ip, None)

    def _guard(self, token):
        """Rate-limit + auth gate. Responds and returns False when the
        request must not proceed."""
        ip = self._client_ip()
        if self._is_blocked(ip):
            self._json(429, {"error": "too many failed attempts"})
            return False
        if not self._auth(token):
            self._note_auth_failure(ip)
            self._json(401, {"error": "unauthorized"})
            return False
        self._note_auth_success(ip)
        return True

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0 or n > MAX_BODY:
            return {}
        try:
            return json.loads(self.rfile.read(n) or b"{}")
        except Exception:
            return {}

    # ---------- agent (Muse) side ----------
    def _agent_get(self, path, qs):
        if path == "/agent/v1/health":
            with _lock:
                pending = len(_queue)
            return self._json(200, {"ok": True, "service": "house-link-relay",
                                    "queued": pending})
        if path == "/agent/v1/title":
            url = (qs.get("url") or [""])[0]
            if not url:
                return self._json(400, {"error": "url required"})
            err = _validate_public_url(url)
            if err:
                return self._json(403, {"error": err})
            try:
                req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
                opener = urllib.request.build_opener(_SafeRedirectHandler())
                with opener.open(req, timeout=15) as r:
                    html = r.read(2_000_000).decode("utf-8", "replace")
                    final = r.geturl()
                import re
                m = re.search(r"<title[^>]*>(.*?)</title>", html, re.S | re.I)
                title = (m.group(1).strip() if m else "")
                return self._json(200, {"title": title, "final_url": final})
            except _ForbiddenHost as e:
                return self._json(403, {"error": str(e)})
            except Exception as e:
                return self._json(502, {"error": str(e)})
        if path == "/agent/v1/result":
            cid = (qs.get("id") or [""])[0]
            with _lock:
                r = _results.get(cid)
            if r is None:
                return self._json(404, {"error": "unknown id"})
            return self._json(200, {"id": cid, "status": r["status"], "data": r["data"]})
        return self._json(404, {"error": "not found"})

    def _agent_post(self, path):
        if path == "/agent/v1/cmd":
            body = self._body()
            op = body.get("op", "")
            args = body.get("args") or {}
            if op not in ("open", "title", "read", "tap", "type", "submit", "screenshot", "back"):
                return self._json(400, {"error": "unknown op"})
            cid = uuid.uuid4().hex[:12]
            with _cond:
                if len(_queue) >= MAX_QUEUE:
                    return self._json(429, {"error": "queue full"})
                _queue.append({"id": cid, "op": op, "args": args})
                _results[cid] = {"status": "queued", "data": None, "ts": time.time()}
                _trim_results_locked()
                _cond.notify_all()
            return self._json(200, {"id": cid, "status": "queued"})
        return self._json(404, {"error": "not found"})

    # ---------- device side ----------
    def _device_get(self, path):
        if path == "/device/v1/ws":
            return self._device_ws()
        if path == "/device/v1/poll":
            deadline = time.time() + 25
            with _cond:
                while not _queue:
                    left = deadline - time.time()
                    if left <= 0:
                        return self._json(200, {"cmd": None})
                    _cond.wait(timeout=left)
                cmd = _queue.pop(0)
                if cmd["id"] in _results:
                    _results[cmd["id"]]["status"] = "sent"
            return self._json(200, {"cmd": cmd})
        return self._json(404, {"error": "not found"})

    def _device_post(self, path):
        if path == "/device/v1/result":
            store_result(self._body())
            return self._json(200, {"ok": True})
        return self._json(404, {"error": "not found"})

    # ---------- device WebSocket ----------
    def _read_exact(self, n):
        buf = b""
        while len(buf) < n:
            chunk = self.rfile.read(n - len(buf))
            if not chunk:
                raise ConnectionError("eof")
            buf += chunk
        return buf

    def _device_ws(self):
        global _ws_conn
        if (self.headers.get("Upgrade") or "").lower() != "websocket":
            return self._json(400, {"error": "websocket required"})
        key = self.headers.get("Sec-WebSocket-Key")
        if not key:
            return self._json(400, {"error": "websocket key required"})
        accept = base64.b64encode(
            hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        self.close_connection = True

        conn = WsConn(self.connection)
        with _ws_lock:
            old = _ws_conn
            _ws_conn = conn
        if old is not None:
            old.close()
        try:
            self._ws_session(conn)
        except Exception:
            pass
        finally:
            conn.close()
            with _ws_lock:
                if _ws_conn is conn:
                    _ws_conn = None

    def _ws_session(self, conn):
        # Sender: waits for queued commands and pushes them; sends a
        # keepalive ping whenever the queue stays empty for a while.
        # The long-poll handler competes for the same queue under _cond,
        # so each command is handed out exactly once on either path.
        def sender():
            while conn.alive:
                cmd = None
                with _cond:
                    if not _queue:
                        _cond.wait(timeout=15)
                    if _queue:
                        cmd = _queue.pop(0)
                        if cmd["id"] in _results:
                            _results[cmd["id"]]["status"] = "sent"
                if cmd is not None:
                    try:
                        conn.send_text(json.dumps({"type": "cmd", "cmd": cmd}))
                    except Exception:
                        with _cond:
                            _queue.insert(0, cmd)
                            if cmd["id"] in _results:
                                _results[cmd["id"]]["status"] = "queued"
                            _cond.notify_all()
                        return
                else:
                    try:
                        conn.send_frame(0x9, b"")
                    except Exception:
                        return

        t = threading.Thread(target=sender, daemon=True)
        t.start()
        try:
            self._ws_read_loop(conn)
        finally:
            conn.alive = False
            with _cond:
                _cond.notify_all()

    def _ws_read_loop(self, conn):
        frag = bytearray()
        frag_op = None
        while conn.alive:
            b1, b2 = self._read_exact(2)
            fin = b1 & 0x80
            op = b1 & 0x0F
            masked = b2 & 0x80
            ln = b2 & 0x7F
            if ln == 126:
                ln = struct.unpack(">H", self._read_exact(2))[0]
            elif ln == 127:
                ln = struct.unpack(">Q", self._read_exact(8))[0]
            if ln > MAX_WS_FRAME:
                return  # oversized frame: drop the connection
            mask = self._read_exact(4) if masked else None
            payload = self._read_exact(ln) if ln else b""
            if mask:
                payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
            if op == 0x8:  # close
                try:
                    conn.send_frame(0x8, b"")
                except Exception:
                    pass
                return
            if op == 0x9:  # ping -> pong
                conn.send_frame(0xA, payload)
                continue
            if op == 0xA:  # pong
                continue
            if op in (0x0, 0x1, 0x2):
                if op != 0x0:
                    frag = bytearray(payload)
                    frag_op = op
                else:
                    frag += payload
                if len(frag) > MAX_WS_FRAME:
                    return  # oversized fragmented message
                if fin:
                    if frag_op == 0x1:
                        self._ws_message(bytes(frag).decode("utf-8", "replace"))
                    frag = bytearray()
                    frag_op = None

    def _ws_message(self, text):
        try:
            msg = json.loads(text)
        except Exception:
            return
        if msg.get("type") == "result":
            store_result(msg)

    # ---------- dispatch ----------
    def do_GET(self):
        u = urlparse(self.path)
        qs = parse_qs(u.query)
        cleanup()
        if u.path.startswith("/agent/"):
            if not self._guard(AGENT_TOKEN):
                return
            return self._agent_get(u.path, qs)
        if u.path.startswith("/device/"):
            if not self._guard(DEVICE_TOKEN):
                return
            return self._device_get(u.path)
        return self._json(404, {"error": "not found"})

    def do_POST(self):
        u = urlparse(self.path)
        cleanup()
        if u.path.startswith("/agent/"):
            if not self._guard(AGENT_TOKEN):
                return
            return self._agent_post(u.path)
        if u.path.startswith("/device/"):
            if not self._guard(DEVICE_TOKEN):
                return
            return self._device_post(u.path)
        return self._json(404, {"error": "not found"})


if __name__ == "__main__":
    print("house-link relay on 127.0.0.1:18797", flush=True)
    ThreadingHTTPServer(("127.0.0.1", 18797), Handler).serve_forever()
