#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Droid-Post 阶段 2/3 验收台 —— 本地静态服务 + HTTP 代理
仅用 Python 标准库，零第三方依赖。

用法:
    python serve.py                  # 监听 127.0.0.1:8765，自动打开浏览器
    python serve.py --port 9000      # 指定本地端口
    python serve.py --no-browser     # 不自动打开浏览器

原理:
    Ktor 服务端未装 CORS 插件，浏览器从本地页面直接 fetch 手机 IP 会被同源策略拦截。
    因此页面把 HTTP 请求 POST 到本脚本的 /proxy，由脚本转发到手机，再把响应回传页面。
    WebSocket 不受同源策略约束，由浏览器直连手机，不经过代理。
"""
from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.error
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

try:
    sys.stdout.reconfigure(errors="replace")
    sys.stderr.reconfigure(errors="replace")
except Exception:
    pass

HERE = Path(__file__).resolve().parent
INDEX_FILE = HERE / "index.html"

# 强制绕过系统代理：本机环境常带 127.0.0.1:7193 之类的代理变量，
# 会把发往手机局域网地址的请求带偏（与此前 git push 被代理带偏同理）。
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class Handler(BaseHTTPRequestHandler):
    server_version = "DroidPostAcceptance/1.0"

    def _send(self, code: int, body, ctype: str = "application/json; charset=utf-8") -> None:
        data = body if isinstance(body, bytes) else str(body).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.send_header("Access-Control-Allow-Methods", "POST, GET, OPTIONS")
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, fmt, *args):
        pass  # 静默，避免刷屏

    def do_OPTIONS(self):
        self._send(204, b"")

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path in ("/", "/index.html"):
            if not INDEX_FILE.exists():
                self._send(500, json.dumps({"error": "index.html not found"}))
                return
            self._send(200, INDEX_FILE.read_bytes(), "text/html; charset=utf-8")
        elif path == "/ping":
            self._send(200, json.dumps({"ok": True, "service": "droid-post-acceptance"}))
        else:
            self._send(404, json.dumps({"error": "not found"}))

    def do_POST(self):
        if self.path.split("?", 1)[0] != "/proxy":
            self._send(404, json.dumps({"error": "not found"}))
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            req = json.loads(self.rfile.read(length).decode("utf-8"))
        except Exception as exc:
            self._send(400, json.dumps({"error": "bad proxy request: %s" % exc}))
            return

        host = str(req.get("host", "")).strip()
        try:
            port = int(req.get("port", 8080))
        except (TypeError, ValueError):
            port = 8080
        method = str(req.get("method", "GET")).upper()
        path = str(req.get("path", "/"))
        if not path.startswith("/"):
            path = "/" + path
        body = req.get("body") or ""
        extra = req.get("headers") or {}
        try:
            timeout = float(req.get("timeout", 10))
        except (TypeError, ValueError):
            timeout = 10.0

        if not host:
            self._send(200, json.dumps({"status": 0, "body": "", "error": "未填写手机 IP", "elapsedMs": 0}))
            return

        url = "http://%s:%d%s" % (host, port, path)
        headers = {"Content-Type": "application/json"}
        headers.update({str(k): str(v) for k, v in extra.items()})
        data = body.encode("utf-8") if body else None
        request = urllib.request.Request(url, data=data, headers=headers, method=method)

        started = time.time()
        try:
            with OPENER.open(request, timeout=timeout) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
                payload = {"status": resp.status, "body": raw, "error": None}
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode("utf-8", errors="replace")
            payload = {"status": exc.code, "body": raw, "error": None}
        except Exception as exc:
            payload = {"status": 0, "body": "", "error": "%s: %s" % (type(exc).__name__, exc)}
        payload["elapsedMs"] = int((time.time() - started) * 1000)
        print("  %-6s %s -> %s (%d ms)%s" % (
            method, url, payload["status"], payload["elapsedMs"],
            "  " + payload["error"] if payload["error"] else ""))
        self._send(200, json.dumps(payload, ensure_ascii=False))


def main():
    parser = argparse.ArgumentParser(description="Droid-Post 阶段 2/3 验收台")
    parser.add_argument("--port", type=int, default=8765, help="本地监听端口，默认 8765")
    parser.add_argument("--no-browser", action="store_true", help="不自动打开浏览器")
    args = parser.parse_args()

    url = "http://127.0.0.1:%d" % args.port
    print("Droid-Post 验收台已启动：%s" % url)
    print("  页面 HTTP 请求经 /proxy 转发到手机；WebSocket 由浏览器直连手机。")
    print("  Ctrl+C 停止。\n")
    if not args.no_browser:
        try:
            webbrowser.open(url)
        except Exception:
            pass
    try:
        ThreadingHTTPServer(("127.0.0.1", args.port), Handler).serve_forever()
    except KeyboardInterrupt:
        print("\n已停止。")


if __name__ == "__main__":
    main()
