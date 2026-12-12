# GtoOverlay

Android app that reads a poker table screenshot, transcribes the visible cards with a
vision LLM, runs a Monte Carlo equity simulation, and shows the equity / pot-odds math.

It is a calculator, not a coach with a chart: it computes nothing but Monte Carlo equity
from the visible board, and the LLM is only used to transcribe cards and phrase the maths
(it is explicitly prompted not to invent ranges).

## Build

CI (`.github/workflows/build.yml`) builds on every push to `main` with Gradle 8.9 and
JDK 17, and uploads `app-debug-apk`.

Locally:

```bash
# needs Gradle 8.9 on PATH (or use Android Studio's bundled Gradle)
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

No `local.properties` is required: `LLM_API_KEY` defaults to the placeholder key inside
`app/build.gradle.kts`. To use your own key, copy `local.properties.example` to
`local.properties` and edit it (never commit that file).

## First run

1. Set `LlmClient.mock = true` before the parse call to verify UI + Monte Carlo offline.
2. Remove it, rebuild, tap **Capture & compute** on a table screenshot.
3. Check the parsed cards in the Hero/Board fields; edit and tap **Recompute** if wrong
   (no API call needed).

## Notes on real-time assistance

This app reads the screen live, which some games classify as real-time assistance and
ban. It computes only Monte Carlo equity from the visible board — pure probability, no
solver, no GTO range charts, no bet-frequency databases, no pre-solved trees — but you
are responsible for whether the platform you use it on allows screen-reading tools.

## Layout

- `ScreenCapture` — one-frame grab via MediaProjection, 3 s timeout.
- `CaptureService` — foreground service that must exist before `getMediaProjection()` on Android 14+.
- `LlmClient.parseHand` — JPEG at `detail: "high"` with a strict JSON schema; caches identical screenshots.
- `Poker.equityOf` — 12k-iteration Monte Carlo.
- `Heuristic.advise` — instant offline recommendation from equity vs pot odds.
- `LlmClient.analyze` — optional Explain button only.
- `CoachViewModel` — capture → parse → sim → heuristic; `explain()` and `recompute()`.
- `Ui` — panel with editable Hero/Board fields, equity display, advice, Recompute + Explain.
