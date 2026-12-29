# Vextor

Vextor is an Android accessibility companion app that exposes the on-screen UI
tree over a token-authenticated local API, so an AI agent or automation script
can inspect and drive any app on the phone — no root, no app-specific patches.

- **Package:** `com.antigem.a11ybridge`
- **Version:** 4.0 (`versionCode` 4)
- **APK:** [`apk/vextor-v4.0.apk`](apk/vextor-v4.0.apk) (301 KB)
- **Minimum Android:** 8.0 (API 26), target API 36
- **Permission:** AccessibilityService only

![Vextor icon](icon_vextor.png)

## Install

1. Copy `apk/vextor-v4.0.apk` to the phone, or install over ADB:
   `adb install -r apk/vextor-v4.0.apk`
2. Open **Vextor** and turn on its Accessibility service when prompted.
3. The local API listens on `127.0.0.1:39218` and requires the `X-Bridge-Token`
   header (shown in the app).

## What v4 adds

All endpoints are semantic-first: they return stable node UIDs, diffs and
compact state instead of raw screenshots.

| Feature | Endpoint / behaviour |
|---|---|
| Tree diff | `/tree?diff=1` → added / changed / removed / unchanged counts + `seq` |
| Stable node UID | `sha1(className\|viewId\|text)[:8]-occurrence` on every node; tap accepts `uid` |
| Failure circuit breaker | failed `wait_node` / tap verification returns at once with `snapshot` (package + up to 3 hints) |
| Tap verification | `expect*` / `expect` / `expectGone` → `verified`, `verifyTimeout`, snapshot on failure |
| Coordinate fallback | `/tap {x,y}` verifies via tree-fingerprint change; `/crop` returns a bounded PNG (max side ≤ 1280) |
| Precision gestures | `/scrub` exact px distance with interpolated points; `/swipe` accepts `steps` |
| Batching | `/batch` runs 1–10 steps in one request, per-step `ok/ms/result`, optional `stopOnError` |
| Compact state | `/state` → package/app, selected node, toggles, `seq` |
| Relay persistence | pending `/result` payloads survive app restarts (`/relay` → `pendingResults`) |

Core routes: `/health`, `/tree`, `/state`, `/tap`, `/swipe`, `/pinch`,
`/scroll`, `/set_text`, `/wait_node`, `/scrub`, `/crop`, `/batch`,
`/back`, `/home`, `/recents`, `/screenshot`, `/relay`, `/doom_bind`.

Optional extras: a direct server bound only to a Tailscale interface
(fail-closed; refuses to start without `tailscale0`) and a Cloudflare Worker
relay for remote agents.

## Verification

v4 was device-tested on Android: `test_v4.py` 20/20 PASS plus `expectGone`
positive/negative and relay pending-result persistence across a force-stop and
relaunch.


## Build from source

Requirements: JDK 17+, Android SDK platform `android-36` and build-tools
`36.0.0-2` (`ANDROID_HOME` or `ANDROID_SDK` set).

```bash
KEYSTORE=/path/to/your.jks KS_PASS=yourpass KEY_ALIAS=youralias VERSION=4 bash build.sh
```

`build.sh` reads the signing password from `KS_PASS` or from an untracked
`keystore/keystore-password` file. Output: `out/a11y-bridge-v4.apk`. Bring your
own keystore — the release keystore is not in this repo.

Source layout: `src/` (MainActivity + A11yService), `res/` (icons, strings,
xml), `tools/a11y-client.py` (command-line API client), `AndroidManifest.xml`,
`build.sh`.

## Repository contents

- `apk/vextor-v4.0.apk` — signed release build
- `src/`, `res/`, `tools/`, `AndroidManifest.xml`, `build.sh` — app source
- `icon_vextor.png` — app icon master
- Releases → `v4.0` — same APK as a direct download asset
