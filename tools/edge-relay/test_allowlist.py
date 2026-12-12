"""Checks the relay's path allowlist in Caddyfile against chat routes and routes that must stay closed.

Run: python -I tools/edge-relay/test_allowlist.py
"""
import pathlib
import re
import sys

caddyfile = pathlib.Path(__file__).with_name("Caddyfile").read_text(encoding="utf-8")
pattern = re.search(r"@chat path_regexp chat (\S+)", caddyfile).group(1)
# Caddy uses Go's RE2; this pattern uses no syntax where Python's re differs.
chat = re.compile(pattern)

allowed = [
    "/health", "/v1/health", "/v1/capabilities", "/v1/models", "/api/model/options", "/v1/skills", "/v1/skills/web",
    "/v1/runs", "/v1/runs/run_1", "/v1/runs/run_1/events", "/v1/runs/run_1/steer", "/v1/runs/run_1/stop",
    "/v1/runs/run_1/resume", "/v1/runs/run_1/approval",
    "/api/sessions", "/v1/sessions", "/api/sessions/s1", "/api/sessions/s1/messages", "/api/sessions/s1/chat/stream",
    "/api/sessions/s1/feedback", "/api/sessions/s1/evidence/r1", "/api/sessions/s1/attachments/i1/0",
    "/uploads", "/uploads/0123456789abcdef0123456789abcdef", "/v1/uploads",
    "/v1/push/devices", "/v1/push/devices/d1", "/v1/push/wakes/w_0123456789abcdef",
]
denied = [
    "/", "/mcp", "/admin", "/v1/admin", "/api/jobs", "/api/jobs/j1", "/api/jobs/j1/run",
    "/api/sessions/s1/desktops", "/api/sessions/s1/desktops/d1/frame",
    "/v1/runs/run_1/steer/extra", "/v1/runs/run_1/other", "/uploads/../admin", "/uploads/not-a-hex-id",
    "/v1/push/wakes", "/v1/push/other", "/v1/healthz", "/api/sessions/s1/messages/x",
]

failures = [p for p in allowed if not chat.match(p)] + [p for p in denied if chat.match(p)]
for path in failures:
    print("wrong:", path)
print(f"{len(allowed)} allowed and {len(denied)} denied paths checked; {len(failures)} wrong")
sys.exit(1 if failures else 0)
