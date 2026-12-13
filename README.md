# GtoOverlay

Android app that reads a poker table's on-screen text, transcribes the visible cards with
a vision LLM, runs a Monte Carlo equity simulation, and shows the equity / pot-odds math.

It is a calculator, not a coach with a chart: it computes nothing but Monte Carlo equity
from the visible board, and the LLM is only used to transcribe cards and phrase the maths
(it is explicitly prompted not to invent ranges).

## Build

CI (`.github/workflows/build.yml`) builds on every push to `main` with Gradle 8.9 and
JDK 17, runs the JVM unit tests, and uploads `app-debug-apk`.

Locally:

```bash
# needs Gradle 8.9 on PATH (or use Android Studio's bundled Gradle)
gradle testDebugUnitTest
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

No `local.properties` is required to build. The app ships with **no API key**: open the
app, tap **API key** (top-right), paste your own Gemini key and tap **Save**. It is stored
in `SharedPreferences` (`gemini_prefs` / `api_key`) and survives restarts. Without a key,
capture and explain fail with `API error 401 — no API key configured. Enter one in Settings.`
The Monte Carlo math runs on-device and needs no key.

> **Why no key is in the repo:** the key is user-supplied at runtime, so nothing secret is
> ever committed and GitHub push protection has nothing to reject.

## Gemini API

- **Endpoint:** `POST https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=<key>`
  with `Content-Type: application/json` (`GeminiProtocol.endpointWithKey`).
- **Auth:** the key is sent as the **`key` URL query parameter**. It is *not* sent as
  `Authorization: Bearer ...` — that is a Google OAuth header, and this key type is
  rejected with `401 API key not valid / ACCESS_TOKEN_TYPE_UNSUPPORTED`.
- **Key source:** `ApiKeyStore` reads `SharedPreferences` (`gemini_prefs` / `api_key`) on
  every request. `LlmClient.init(context)` is called from `MainActivity.onCreate`; if it
  was never called, the lookup yields no key and the 401 message above is thrown rather
  than crashing.
- **Reading:** the accessibility service's screen text goes into the `contents` payload
  with an instruction to answer with strict JSON only, in the shape
  `{"heroCards": "AsKd", "board": "7h8c2s", "pot": 4.5, "toCall": 1.5, "numPlayers": 6, "position": "BTN"}`.
- **Validation:** `GeminiProtocol.parseTable` reads `candidates[0].content.parts[0].text`,
  strips markdown fences, and rejects the answer unless every field is present and
  well-formed. Only a validated state reaches `Poker.equityOf`; otherwise the overlay
  shows `Couldn't read table — retry` and no equity is computed.

## Model

Both the vision and text calls use **`gemini-3.5-flash-lite`** (the previous
`gemini-2.5-flash-lite` id is retired). The id was checked against Google's official
model list, https://ai.google.dev/gemini-api/docs/models, and carries no version suffix.
It is set once in `app/build.gradle.kts` as `LLM_VISION_MODEL` / `LLM_TEXT_MODEL` and
read through `BuildConfig`, so overriding it in `local.properties` is enough.

## Permissions the app asks for

| Permission | Why | How the user grants it |
|---|---|---|
| `SYSTEM_ALERT_WINDOW` | floating draw-over-apps panel | `Settings.ACTION_MANAGE_OVERLAY_PERMISSION` with the app's package URI |
| `BIND_ACCESSIBILITY_SERVICE` | read on-screen text | `Settings.ACTION_ACCESSIBILITY_SETTINGS` |
| `FOREGROUND_SERVICE_MEDIA_PROJECTION` | one-frame screenshot | system capture consent dialog |
| `CAMERA` | optional back-camera capture source | runtime permission dialog |

Both settings screens are reachable from the buttons on the main screen; the app
re-reads their state on `ON_RESUME`, so the labels flip to `ON` when you come back.

## Capture sources

Two sources feed the same pipeline; nothing downstream knows which one produced a frame.

- **Screen capture** (default). Consent is asked **once**. The projection lives in
  `CaptureService`, not in `MainActivity`, so it survives the user switching to the poker
  game — which is the normal case, because GO is tapped from inside the game.
  `ScreenCapture` creates its `VirtualDisplay` **once** and reuses it: Android 14 allows
  only one `createVirtualDisplay` per projection, and the old per-grab display is what
  made every capture after the first fail.
- **Back camera** (Settings → *Use back camera*). `CameraService` binds CameraX to its own
  lifecycle, so the camera keeps running across an app switch. Frames are converted to a
  `Bitmap` and handed to the same Gemini vision call. If permission is denied or there is
  no rear lens, the app says so and falls back to screen capture.

`ScreenCapture.State` distinguishes **never granted** from **granted but ended**, so the
overlay can say which happened instead of always asking for permission again. Re-granting
is the exception path: `ConsentActivity` is a transparent, no-UI activity that raises the
system dialog without pulling the user out of their game.

## Suit identification is by COLOR

This game does **not** use standard deck coloring. The mapping is specific to its palette:

| Color | Suit | Letter |
|---|---|---|
| RED | hearts | `h` |
| BLACK | spades | `s` |
| GREEN | clubs | `c` |
| BLUE | diamonds | `d` |

The Gemini prompt (`GeminiProtocol.SUIT_COLOR_RULES`) states this mapping, tells the model
to identify suits by color alone and to ignore shape/silhouette entirely, and asks it to
restate the mapping in its output. `GeminiProtocol.scanCards` also accepts the color words
themselves, so an answer of `"Ace red"` parses to `Ah`. There is no shape-matching code
anywhere in the app. **If the game's palette changes, update `SUIT_COLOR_RULES` and the
color-word block in `scanCards` together.**

## First run

1. Open the app and tap **Allow screen capture (once)**. The label becomes
   `Screen capture: READY` and stays ready across app switches.
2. Tap **Enable overlay** once to grant the permission, then again to show the panel.
3. Switch to the poker game and tap the floating **GO**. It captures, reads, simulates and
   updates the panel in place.
4. Check the parsed cards in the Hero/Board fields; edit and tap **Recompute** if wrong
   (no API call needed).

## Notes on real-time assistance

This app reads the screen live, which some games classify as real-time assistance and
ban. It computes only Monte Carlo equity from the visible board — pure probability, no
solver, no GTO range charts, no bet-frequency databases, no pre-solved trees — but you
are responsible for whether the platform you use it on allows screen-reading tools.

## Layout

- `CoachEngine` — the capture → read → simulate pipeline, owned by the process. GO calls
  this directly, so it works with no activity alive.
- `CoachViewModel` — a thin view over `CoachEngine.state` for the in-app panel.
- `ScreenCapture` — persistent MediaProjection session; one `VirtualDisplay`, reused.
- `CaptureService` — foreground service that owns the projection (required before
  `getMediaProjection()` on Android 14+).
- `CameraCapture` / `CameraService` — CameraX back-camera source and its foreground service.
- `CaptureSettings` — persisted capture-source preference.
- `ConsentActivity` — transparent activity that raises the capture consent dialog.
- `ScreenReaderService` — accessibility service; `latestScreenText()` exposes the last read text.
- `OverlayService` — draggable `TYPE_APPLICATION_OVERLAY` panel; `show` / `update` / `hide`.
- `LlmClient.parseTableFromImage` — sends the screenshot to `generateContent` and returns a
  validated `HandState`.
- `GeminiProtocol` — request body, `candidates[0].content.parts[0].text` extraction,
  fence stripping and the strict field/card/range validation gate.
- `Poker.equityOf` — 12k-iteration Monte Carlo; pot odds = `toCall / (pot + toCall)`
  when `toCall > 0`, otherwise equity only.
- `Heuristic.advise` — instant offline recommendation from equity vs pot odds.
- `LlmClient.analyze` — optional Explain button only.
- `Ui` — panel with editable Hero/Board fields, equity display, advice, Recompute + Explain.

## Screen reading and the overlay

- `ScreenReaderService` — an `AccessibilityService` with `canRetrieveWindowContent="true"`
  and `accessibilityEventTypes="typeWindowStateChanged|typeWindowContentChanged"`
  (see `res/xml/accessibility_service_config.xml`). It walks the active window's node
  tree and keeps the latest text. The rest of the app reads it with
  `ScreenReaderService.latestScreenText()`; `isEnabled()` tells you whether the user has
  the service switched on.
- `OverlayService` — a `WindowManager` + `TYPE_APPLICATION_OVERLAY` panel inflated from
  `res/layout/overlay_panel.xml`. It is draggable (touch listener moves the window
  params), semi-transparent, and closable. Its content is data-driven:
  `OverlayService.show(ctx, text)` starts it, `OverlayService.update(text)` pushes new
  content, `OverlayService.hide(ctx)` stops it. `CoachViewModel` already pushes the
  equity / pot-odds / advice line after every capture and recompute.

## First run

1. Set `LlmClient.mock = true` before the parse call to verify UI + Monte Carlo offline.
2. Remove it, rebuild, enable screen reading, then tap **Capture & compute** on a table.
3. Check the parsed cards in the Hero/Board fields; edit and tap **Recompute** if wrong
   (no API call needed).
4. Tap **Enable overlay** once to grant the permission, then again to show the panel.

## Notes on real-time assistance

This app reads the screen live, which some games classify as real-time assistance and
ban. It computes only Monte Carlo equity from the visible board — pure probability, no
solver, no GTO range charts, no bet-frequency databases, no pre-solved trees — but you
are responsible for whether the platform you use it on allows screen-reading tools.

## Layout

- `ScreenCapture` — one-frame grab via MediaProjection, 3 s timeout.
- `CaptureService` — foreground service that must exist before `getMediaProjection()` on Android 14+.
- `ScreenReaderService` — accessibility service; `latestScreenText()` exposes the last read text.
- `OverlayService` — draggable `TYPE_APPLICATION_OVERLAY` panel; `show` / `update` / `hide`.
- `LlmClient.parseTable` — sends the accessibility screen text to `generateContent` and
  returns a validated `HandState`; caches identical screen text.
- `GeminiProtocol` — request body, `candidates[0].content.parts[0].text` extraction,
  fence stripping and the strict field/card/range validation gate.
- `Poker.equityOf` — 12k-iteration Monte Carlo; pot odds = `toCall / (pot + toCall)`
  when `toCall > 0`, otherwise equity only.
- `Heuristic.advise` — instant offline recommendation from equity vs pot odds.
- `LlmClient.analyze` — optional Explain button only.
- `CoachViewModel` — capture → parse → sim → heuristic; `explain()`, `recompute()`, `pushToOverlay()`.
- `Ui` — panel with editable Hero/Board fields, equity display, advice, Recompute + Explain.
