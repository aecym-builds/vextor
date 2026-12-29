#!/usr/bin/env python3
"""Client for the A11y Bridge companion (AccessibilityService, 127.0.0.1:39218).

Examples:
  python3 a11y-client.py ping
  python3 a11y-client.py tree --clickable-only
  python3 a11y-client.py tap-node --text "New project"
  python3 a11y-client.py tap-xy 540 960
  python3 a11y-client.py swipe 900 1400 300 1400 600
  python3 a11y-client.py swipe 900 1400 300 1400 600 --points "700,1450;500,1380"
  python3 a11y-client.py pinch 540 1400 200 600 400
  python3 a11y-client.py scroll-node --direction forward --view-id recycler
  python3 a11y-client.py set-text "hello world"
  python3 a11y-client.py wait-node --text-contains "Export" --timeout 8000
  python3 a11y-client.py shot /sdcard/Download/a11y.png
"""

import argparse
import json
import sys
import urllib.error
import urllib.request

DEFAULT_PORT = 39218
DEFAULT_TOKEN = "capcut-ai-bridge"


def call(port, token, path, body=None, timeout=75):
    url = "http://127.0.0.1:%d%s" % (port, path)
    data = json.dumps(body).encode("utf-8") if body is not None else None
    headers = {"X-Bridge-Token": token}
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            ctype = resp.headers.get("Content-Type", "")
            raw = resp.read()
    except urllib.error.HTTPError as exc:
        raw = exc.read()
        ctype = exc.headers.get("Content-Type", "") if exc.headers else ""
    except OSError as exc:
        print(json.dumps({"ok": False, "error": str(exc)}))
        return 1, None, ""
    if ctype.startswith("image/"):
        return 0, raw, ctype
    text = raw.decode("utf-8", "replace")
    print(text)
    try:
        return (0 if json.loads(text).get("ok") else 1), text, ctype
    except ValueError:
        return 1, text, ctype


def add_selector(p, text_opt="--text"):
    g = p.add_argument_group("selector")
    g.add_argument("--id", help="node id/path from tree, e.g. 0.1.3")
    g.add_argument(text_opt, dest="text", help="exact text match")
    g.add_argument("--text-contains", dest="textContains")
    g.add_argument("--view-id", dest="viewId")
    g.add_argument("--desc", dest="desc")
    g.add_argument("--desc-contains", dest="descContains")
    g.add_argument("--class-name", dest="className")
    g.add_argument("--package", dest="package")
    g.add_argument("--index", type=int, default=0, help="0-based match index (default 0)")
    g.add_argument("--clickable", action="store_true", default=None)
    g.add_argument("--scrollable", action="store_true", default=None)
    g.add_argument("--editable", action="store_true", default=None)
    g.add_argument("--focused", action="store_true", default=None)


def selector_body(args):
    body = {}
    for k in ("id", "text", "textContains", "viewId", "desc", "descContains",
              "className", "package", "index", "clickable", "scrollable", "editable", "focused"):
        v = getattr(args, k, None)
        if v is not None:
            body[k] = v
    return body


def main():
    parser = argparse.ArgumentParser(description="A11y companion client")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument("--token", default=DEFAULT_TOKEN)
    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("ping")

    p = sub.add_parser("tree", help="get_ui_tree")
    p.add_argument("--clickable-only", action="store_true")
    p.add_argument("--out", help="also write raw JSON to this file")

    p = sub.add_parser("tap-node", help="tap a node by id/selector (ACTION_CLICK, gesture fallback)")
    add_selector(p)
    p.add_argument("--prefer-gesture", action="store_true")

    p = sub.add_parser("tap-xy")
    p.add_argument("x", type=float)
    p.add_argument("y", type=float)
    p.add_argument("--duration", type=int, default=60)

    p = sub.add_parser("swipe")
    p.add_argument("x1", type=float)
    p.add_argument("y1", type=float)
    p.add_argument("x2", type=float)
    p.add_argument("y2", type=float)
    p.add_argument("duration", type=int, nargs="?", default=600)
    p.add_argument("--points", help="intermediate points 'x,y;x,y' or JSON [[x,y],...]")

    p = sub.add_parser("pinch")
    p.add_argument("cx", type=float)
    p.add_argument("cy", type=float)
    p.add_argument("start_span", type=float)
    p.add_argument("end_span", type=float)
    p.add_argument("duration", type=int, nargs="?", default=400)
    p.add_argument("--axis", choices=("vertical", "horizontal"), default="vertical")

    p = sub.add_parser("scroll-node", help="node scroll action, gesture drag fallback")
    add_selector(p)
    p.add_argument("--direction", choices=("forward", "backward"), default="forward")
    p.add_argument("--axis", choices=("vertical", "horizontal"), default="vertical",
                   help="axis for gesture fallback (default vertical)")
    p.add_argument("--drag", action="store_true", help="skip node action, force gesture drag fallback")
    p.add_argument("--duration", type=int, default=450)

    p = sub.add_parser("set-text", help="set text on focused field (or selector), ACTION_SET_TEXT then paste fallback")
    p.add_argument("text")
    add_selector(p, text_opt="--match-text")
    p.add_argument("--paste", action="store_true", help="use clipboard paste directly")

    p = sub.add_parser("wait-node", help="poll for a node until timeout")
    add_selector(p)
    p.add_argument("--timeout", type=int, default=5000)
    p.add_argument("--interval", type=int, default=150)

    p = sub.add_parser("shot", help="last-resort screenshot")
    p.add_argument("out")
    p.add_argument("--json", action="store_true", help="print error JSON instead of writing on failure")

    p = sub.add_parser("back", help="GLOBAL_ACTION_BACK")
    p = sub.add_parser("home", help="GLOBAL_ACTION_HOME")
    p = sub.add_parser("recents", help="GLOBAL_ACTION_RECENTS")

    p = sub.add_parser("tap_ruler_at_time", help="closed-loop ruler scrub to exact seconds")
    p.add_argument("seconds", type=float)
    p.add_argument("--ruler-y", type=float, default=1475)
    p.add_argument("--start-x", type=float, default=900)
    p.add_argument("--end-x", type=float, default=300)
    p.add_argument("--max-attempts", type=int, default=8)
    p.add_argument("--interval-ms", type=int, default=500)
    p.add_argument("--tolerance-sec", type=float, default=0.5)

    p = sub.add_parser("detect-dialog", help="list dialog/popup windows")
    p.add_argument("--timeout", type=int, default=5000)

    args = parser.parse_args()
    port, token = args.port, args.token

    if args.cmd == "ping":
        code, _, _ = call(port, token, "/ping")
        sys.exit(code)

    if args.cmd == "tree":
        body = {}
        if args.clickable_only:
            body["clickableOnly"] = True
        code, text, _ = call(port, token, "/get_ui_tree", body)
        if args.out and text:
            try:
                with open(args.out, "w") as fh:
                    fh.write(text)
            except OSError as exc:
                print(json.dumps({"ok": False, "error": "write failed: %s" % exc}))
        sys.exit(code)

    if args.cmd == "tap-node":
        body = selector_body(args)
        if args.prefer_gesture:
            body["preferGesture"] = True
        code, _, _ = call(port, token, "/tap_node", body)
        sys.exit(code)

    if args.cmd == "tap-xy":
        code, _, _ = call(port, token, "/tap_xy", {"x": args.x, "y": args.y, "duration": args.duration})
        sys.exit(code)

    if args.cmd == "swipe":
        body = {"x1": args.x1, "y1": args.y1, "x2": args.x2, "y2": args.y2, "duration": args.duration}
        if args.points:
            pts = args.points.strip()
            if pts.startswith("["):
                try:
                    body["points"] = json.loads(pts)
                except ValueError as exc:
                    print(json.dumps({"ok": False, "error": "bad --points JSON: %s" % exc}))
                    sys.exit(1)
            else:
                body["points"] = pts
        code, _, _ = call(port, token, "/swipe", body)
        sys.exit(code)

    if args.cmd == "pinch":
        code, _, _ = call(port, token, "/pinch", {
            "cx": args.cx, "cy": args.cy, "startSpan": args.start_span,
            "endSpan": args.end_span, "duration": args.duration, "axis": args.axis,
        })
        sys.exit(code)

    if args.cmd == "scroll-node":
        body = selector_body(args)
        body.update({"direction": args.direction, "axis": args.axis,
                     "drag": args.drag, "duration": args.duration})
        code, _, _ = call(port, token, "/scroll_node", body)
        sys.exit(code)

    if args.cmd == "back":
        code, _, _ = call(port, token, "/back")
        sys.exit(code)
    if args.cmd == "home":
        code, _, _ = call(port, token, "/home")
        sys.exit(code)
    if args.cmd == "recents":
        code, _, _ = call(port, token, "/recents")
        sys.exit(code)

    if args.cmd == "tap_ruler_at_time":
        code, _, _ = call(port, token, "/tap_ruler_at_time", {
            "seconds": args.seconds, "rulerY": args.ruler_y,
            "startX": args.start_x, "endX": args.end_x,
            "maxAttempts": args.max_attempts, "intervalMs": args.interval_ms,
            "toleranceSec": args.tolerance_sec,
        })
        sys.exit(code)

    if args.cmd == "detect-dialog":
        code, _, _ = call(port, token, "/detect_dialog", {}, timeout=max(5, args.timeout / 1000 + 5))
        sys.exit(code)

    if args.cmd == "set-text":
        body = selector_body(args)
        body["text"] = args.text
        if args.paste:
            body["paste"] = True
        code, _, _ = call(port, token, "/set_text", body)
        sys.exit(code)

    if args.cmd == "wait-node":
        body = selector_body(args)
        body.update({"timeoutMs": args.timeout, "intervalMs": args.interval})
        code, _, _ = call(port, token, "/wait_for_node", body, timeout=max(75, args.timeout / 1000 + 10))
        sys.exit(code)

    if args.cmd == "shot":
        code, data, ctype = call(port, token, "/screenshot", timeout=15)
        if code == 0 and isinstance(data, bytes):
            try:
                with open(args.out, "wb") as fh:
                    fh.write(data)
            except OSError as exc:
                print(json.dumps({"ok": False, "error": "write failed: %s" % exc}))
                sys.exit(1)
            print(json.dumps({"ok": True, "path": args.out, "bytes": len(data)}))
            sys.exit(0)
        sys.exit(code or 1)


if __name__ == "__main__":
    main()
