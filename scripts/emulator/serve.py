#!/usr/bin/env python3
"""Static server for the emulator test pages (see NOTES-emulator.md): Range requests (media needs them), two ports (two origins),
and /log?m=... which appends a line to the log file (the pages report their results there)."""
import http.server, os, re, sys, threading, time, urllib.parse

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "pages")
LOG = sys.argv[1] if len(sys.argv) > 1 else "/tmp/emulator-pages.log"
PORTS = [int(p) for p in (sys.argv[2] if len(sys.argv) > 2 else "8000,8001").split(",")]
TYPES = {".html": "text/html; charset=utf-8", ".js": "text/javascript", ".mp4": "video/mp4", ".m4a": "audio/mp4", ".mp3": "audio/mpeg", ".json": "application/json", ".css": "text/css"}
lock = threading.Lock()

def log(line):
    with lock, open(LOG, "a") as f: f.write("%.3f %s\n" % (time.time(), line))

class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def do_OPTIONS(self):
        self.send_response(204); self.send_header("Access-Control-Allow-Origin", "*"); self.send_header("Access-Control-Allow-Headers", "*"); self.send_header("Content-Length", "0"); self.end_headers()
    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0); body = self.rfile.read(n) if n else b""
        u = urllib.parse.urlparse(self.path)
        if u.path == "/log": log("port %d post: %s" % (self.server.server_port, body.decode("utf-8", "replace")[:500]))
        self.send_response(204); self.send_header("Access-Control-Allow-Origin", "*"); self.send_header("Content-Length", "0"); self.end_headers()
    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        if u.path == "/log":
            log("port %d %s" % (self.server.server_port, urllib.parse.parse_qs(u.query).get("m", [""])[0][:500]))
            self.send_response(204); self.send_header("Access-Control-Allow-Origin", "*"); self.send_header("Content-Length", "0"); self.end_headers(); return
        rel = urllib.parse.unquote(u.path).lstrip("/") or "index.html"
        p = os.path.normpath(os.path.join(ROOT, rel))
        if not p.startswith(ROOT) or not os.path.isfile(p):
            self.send_response(404); self.send_header("Content-Length", "0"); self.end_headers(); return
        data = open(p, "rb").read(); total = len(data)
        ctype = TYPES.get(os.path.splitext(p)[1], "application/octet-stream")
        rng = self.headers.get("Range"); code = 200; hdr = {}
        if rng and (m := re.match(r"bytes=(\d*)-(\d*)$", rng.strip())):
            a, b = m.groups()
            if a == "": s, e = max(0, total - int(b)), total - 1
            else: s, e = int(a), (int(b) if b else total - 1)
            e = min(e, total - 1)
            if s > e: self.send_response(416); self.send_header("Content-Range", "bytes */%d" % total); self.send_header("Content-Length", "0"); self.end_headers(); return
            data = data[s:e + 1]; code = 206; hdr["Content-Range"] = "bytes %d-%d/%d" % (s, e, total)
        log("port %d GET %s%s" % (self.server.server_port, u.path, (" " + rng) if rng else ""))
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(data))); self.send_header("Accept-Ranges", "bytes")
        self.send_header("Access-Control-Allow-Origin", "*"); self.send_header("Cache-Control", "no-store")
        for k, v in hdr.items(): self.send_header(k, v)
        self.end_headers()
        try: self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError): pass

class S(http.server.ThreadingHTTPServer):
    daemon_threads = True; request_queue_size = 64

if __name__ == "__main__":
    open(LOG, "a").close()
    for port in PORTS[1:]: threading.Thread(target=S(("127.0.0.1", port), H).serve_forever, daemon=True).start()
    log("serving %s on %s" % (ROOT, PORTS))
    S(("127.0.0.1", PORTS[0]), H).serve_forever()
