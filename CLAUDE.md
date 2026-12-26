# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

AMBIENT is a single-file PWA "cockpit" dashboard for a worn glasses display — a web-native home screen for
a device whose stock UI is a streaming storefront. No build system, no package.json, no bundler, no test
suite: hand-written HTML/CSS/JS served as static files from GitHub Pages, plus one Cloudflare Worker for
anything needing a secret or a server. Sibling projects `Instantbook/LEXIS` and `Instantbook/NOUS` use the
same deployment pattern.

## Repo and deploy

This directory is a git clone of **`Instantbook/AMBIENT`** (public, branch `main`), and GitHub Pages
deploys **from `main` at root** to <https://instantbook.github.io/AMBIENT/>. So the deploy is just
`git push` — every commit to `main` republishes. There is no build step and no staging environment;
`main` is production.

Tracked files live at the repo root: `index.html` (the entire app), `companion.html` (phone remote),
`sw.js`, `manifest.json`, `icon.png`, `ambient-worker.js` (Cloudflare Worker reference source — deployed
separately, not by Pages), `SETUP.md`, and archived `ambient-v*.zip` build packages.

### The Android wrapper (`app/`)

`app/` is a ~29 KB WebView host that loads the *hosted* page — a shell, not a fork, so `git push` is still
the entire deploy process and the APK rarely needs reinstalling. It exists because the device's stock
browser cannot drive this app at all (see "The cursor problem" below).

Build with `bash app/build.sh` — it drives `aapt2`/`javac`/`d8`/`zipalign`/`apksigner` directly using
build-tools 35 and the JDK bundled with Android Studio (`Android Studio1/jbr` — the first Android Studio
install's JBR is broken, missing `jvm.cfg` and `javac`). No gradle, no daemon, nothing to download. Build
output goes to a temp dir outside Dropbox, because Dropbox holds handles that make `rm -rf build` fail
with "Device or resource busy". Then `adb install -r <apk>`.

`app/debug.keystore` is gitignored and generated on first build. An earlier commit leaked one into this
public repo, so that key was rotated; if you regenerate it again, the app must be **uninstalled** before
reinstalling (signature mismatch), which also wipes its localStorage.

Untracked local-only files, ignored via `.git/info/exclude` (which is local to `.git/` and never pushed):
`info.md` (a pasted transcript of the claude.ai session that designed v11 — historical context, not
documentation), `extracted/` (a scratch unzip of `ambient-v11.zip`), `docs/` (live TV stream URLs) and
`books/`. The last two are excluded because **the repo is public and every commit here runs `git add -A`**
— anything dropped in the working tree is published unless it is listed there first.

**`CLAUDE.md` itself is tracked and public**, despite an earlier version of this paragraph claiming
otherwise. Nothing secret has gone into it (the Worker URL is not a credential — `ALLOW_ORIGIN` is the
actual lock), but write it as a public file, because it is one.

### The Cloudflare Worker

Deployed and live at **`https://ambient-worker.dbazos1.workers.dev`** (account `dbazos1`).
Config is `wrangler.toml`; redeploy with `npx wrangler deploy` from the repo root. It is a *separate*
Worker from the NOUS one (`curly-term-5539`, a generic fetch proxy with a shared-secret `k=` param — it
has nothing reusable for AMBIENT).

| Endpoint | State | Needs |
|---|---|---|
| `/feeds` | ✅ ~177 headlines, 7 publishers (40/feed) | `FEEDS` var |
| `/radio` | ✅ scrapes greek-radio.gr for stream URLs | — |
| `/ws` | ✅ Durable Objects available on this plan | `ROOMS` binding |

`/claude` was removed: the remote's voice button already reaches Google's assistant and speaks its answer
into the headset, so a second AI in a tile earned nothing. `ANTHROPIC_API_KEY` is still stored as a secret
on this Worker and is now inert — delete it whenever.

- **Secrets are per-Worker, not per-account.** The key initially went onto the NOUS Worker and `/claude`
  kept returning `no key configured`.
- **`wrangler secret put` reads stdin**, so it cannot be run through Claude Code's `!` prefix — it gets EOF
  and silently stores an *empty* secret that still shows up in `secret list`. Use a real terminal or the
  dashboard. (`wrangler login` works through `!` because it hands off to a browser.)
- **Dashboard plaintext Variables get wiped by `wrangler deploy`** — `[vars]` in `wrangler.toml` replaces
  them. Secrets survive.
- `ALLOW_ORIGIN` is the real access control; the room code is pairing convenience, not authentication.

### Known drift

`SETUP.md` in the repo is a **v6-era document** and is now many versions behind — it predates the bezel
layout, the wrapper app, the config file, MUSIC, and the current control scheme. Treat this file as the
documentation and `SETUP.md` as an artifact until someone rewrites it.

## Two gotchas that have already caused a production outage

**1. `sw.js`'s `SHELL` array is atomic.** The install handler calls `cache.addAll(SHELL)`, and `addAll`
rejects entirely if *any* one URL fails — which rejects `waitUntil`, so the service worker never installs
and silently re-fails on every load, leaving zero shell caching. This actually happened: `manifest.json`
was listed in `SHELL` but never uploaded to the repo, 404'd, and killed the SW completely (fixed in
`90ed780`). **Any file added to `SHELL` must exist at the deployed path**, and after touching `SHELL` it's
worth confirming the SW actually reaches `activated` rather than assuming.

**2. Bump both version constants together.** `APP_VERSION` in `index.html` and `CACHE` in `sw.js` must
move as a pair on *every* change to a cached file, or the service worker keeps serving stale files after a
deploy. The SYSTEM card renders `APP_VERSION`, which is the quickest way to confirm what a device is
actually running.

**3. `cache.addAll()` fetches through the HTTP cache — this caused the long-standing "deploys don't reach
the device" bug.** GitHub Pages serves the shell with `Cache-Control: max-age=600`. A newly installed
service worker would fetch `index.html`, get the *previous* deploy back out of the HTTP cache, and store
that under the new cache name: the version constant moved and the content did not. The symptom was a
SYSTEM tile stuck on the old version through a restart *and* a reinstall, because each reload re-primed
the same stale ten-minute window — which is why `pm clear` looked like the only cure.

Fixed by fetching the shell as `new Request(u,{cache:"reload"})`, which forces the network and refreshes
the HTTP cache on the way past. **Keep that flag.** Registration is otherwise correct and was never the
problem: `updateViaCache:"none"`, `reg.update()` on load and every 10 minutes, `skipWaiting` +
`clients.claim`, and a reload on `controllerchange` deferred while audio plays.

`adb shell pm clear <package>` still forces a version on immediately, but it wipes localStorage — room
code, scenes, starred stations — so it should now be a last resort rather than routine.

## Target device (verified over ADB, not assumed)

The RayNeo Pocket TV is a rebadged **Homatics / SEI Robotics `SEI700GHMG`** ("XR Theater G"), **Android 12
(SDK 31)**, Amlogic. The glasses are a 1080p display with no camera.

**Correction, measured over ADB: the box DOES have motion sensors.** An earlier version of this file
said it had none and that "nothing AR-shaped is possible by design" — wrong, and wrong in the
direction that stops anyone looking:

```
lsm6dsr_gyro   android.sensor.gyroscope_uncalibrated      6-833 Hz
lsm6dsr_accel  android.sensor.accelerometer_uncalibrated  1-833 Hz
feature:android.hardware.sensor.accelerometer
feature:android.hardware.sensor.gyroscope
```

That is an **LSM6DSR**, a 6-axis ST IMU, reading live gravity (`0.45, 0.12, 9.69` sitting level).
Only the *uncalibrated* variants are published, which matters because Chromium's `DeviceMotionEvent`
normally binds the calibrated ones — so whether the **page** can read them, or whether it needs
`SensorManager` in the bridge, is a separate question from whether the hardware exists.
`tilt.html` at the repo root is the probe for exactly that, and it also answers the bigger
question: **whether the IMU sits in the box or in the glasses** (hold one still, move the other).
Head tracking is only on the table if it is in the glasses.

**There is no system-level pointer, though.** `getevent -lp` lists only `virtual-search`,
`cec_input`, `fd650b_indev`, `gpio_keypad`, `vad_keypad` and `input_btrcu` — not one of them
exposes `REL_X`/`REL_Y` or `BTN_MOUSE`. So the "air mouse" that other apps (e.g. HBrowser) offer is
something each app builds from these sensors itself. There is no mouse device to inherit: anything
AMBIENT wants here, it reads and draws itself.

- **ADB**: `adb.exe` at `%LOCALAPPDATA%\Android\platform-tools\adb.exe`. USB debugging is enabled and this
  machine is authorized. Works over the charging/data USB-C port (the other port is DisplayPort-out to the
  glasses), simultaneously with MTP.
- **Screenshots work**: `adb shell screencap -p /sdcard/x.png` then `adb pull` — so device state is
  directly observable, and layout changes can be verified visually instead of described. Do **not** pipe
  `adb exec-out screencap -p` through a PowerShell `>` redirect; it corrupts the binary with a BOM. Write
  to the device and pull, or redirect via the Bash tool.
- **microSD**: real path `/storage/3238-3332/` (477 GB). `/AMBIENT/` exists there with `music/ movies/
  photos/ podcasts/ soundscapes/ radio/ feeds/ scenes/ docs/ maps/`. Internal storage is
  `/storage/emulated/0/` (51 GB). Both are also reachable over MTP as `Internal shared storage` and `disk`.
- **Browser**: `com.tcl.browser` (Play-updated, current); `com.nes.browser` is a vendor system stub that
  ignores VIEW intents entirely. WebView is **Chromium 120**, which covers every feature the app uses (CSS
  grid, `clamp()`, custom properties, WebAudio `AnalyserNode`, `speechSynthesis`, service workers,
  `AbortSignal.timeout`) — no polyfills needed.
- **Sideloading**: `adb install foo.apk` works directly and bypasses the "unknown sources" toggle.
- **Verified working on hardware**: every card. Radio and local music both play with a real FFT driving the
  visualiser, headlines and Greek stations come through the deployed Worker, and the companion relay pairs.

### The box boots in 2024, and TLS cannot work until NTP lands

**"Limited or no internet" on this device usually means the clock, not the network.** The box has no
RTC battery, so it powers on believing it is **2024-05-22** — a firmware-baked date — and until NTP
corrects it **every TLS handshake fails**, because certificates issued in the real year are "not yet
valid" to a device living two years in the past.

Caught in `dumpsys network_stack`, where the log timestamp and the server's own `Date` header
disagree by 2.4 years:

```
2024-05-22T06:37:18  PROBE_HTTP   http://connectivitycheck.gstatic.com/generate_204  ret=204
2024-05-22T06:37:18  PROBE_HTTPS  https://www.google.com/generate_204
                     SSLHandshakeException: Chain validation failed
2024-05-22T06:37:18  PROBE_FALLBACK http://play.googleapis.com/generate_204          ret=204
                     ...Date=[Sat, 17 Oct 2026 04:53:30 GMT]
```

Every **HTTP** probe passes and every **HTTPS** probe fails. Android's connectivity check needs the
HTTPS one, so it flags the network limited — **on every SSID, including a phone hotspot**, which is
the tell that it is not the WiFi. `ping` and DNS work throughout, which is what makes it so
misleading.

What this explains, and all of it was chased elsewhere first:

- **`location.assign()` to an https URL silently doing nothing.** The TLS handshake fails, the
  service worker's `caches.match(...) || fetch(...)` rejects, and a rejected `respondWith` makes the
  navigation fail with no error anywhere. LAUNCH looked broken; it was not.
- **AMBIENT itself still running perfectly** while everything new failed — it is served from the
  service-worker cache and needs no network at all. A healthy-looking app is not evidence of a
  healthy network here.
- Sporadic "Failed to fetch" across cards after a cold boot.

`auto_time` is `1`, so it self-heals once NTP replies; the window is however long that takes.
`ntp_server` was `null` (default `time.android.com`) and is now pinned:

```
settings put global ntp_server time.google.com     # revert: settings delete global ntp_server
```

**On a captive network (plane, hotel) it does NOT self-heal**, and this was the real reason
WestJet, Porter and Marriott Wi-Fi "failed at the web page": the portal blocks NTP until you
sign in, the sign-in page is https, and https fails until NTP lands. A circle. `Net.java`
breaks it — see "Wi-Fi sign-in" below. `ro.build.date.utc` is 1716384749, which is exactly
the 2024-05-22 the box boots into: SystemServer clamps the clock to the build date.

**Diagnosis order for any "no internet" report on this box:** compare `adb shell date -u` against
real time FIRST, then read `dumpsys network_stack | grep PROBE_`. If HTTP passes and HTTPS fails on
chain validation, it is the clock and it will clear itself. Do not restart the router.

### The battery is not where Android keeps batteries

**Every standard battery API returns placeholders on this box.** Verified over ADB:
`/sys/class/power_supply/` is **empty**, the health HAL reports `present: false`, and
`dumpsys battery` gives `level: 50`, `voltage: 4`, `Charge counter: 10`, `status`/`health` both
UNKNOWN. So `BatteryManager.BATTERY_PROPERTY_CAPACITY` and `ACTION_BATTERY_CHANGED` both come
back with nothing usable (`-1` in the bridge), while the device's own settings screen happily
shows a real percentage.

The level is read off an MCU over a serial link — note `com.sei.serialportservice` — and the
vendor publishes it into **`Settings.Global`**:

| key | meaning |
|---|---|
| `battery` | level 0-100 (the real one) |
| `battery_discharging` | `0` = on the charger, `1` = on battery |
| `battery_temperature` | °C |

Plain readable settings: no permission, no vendor SDK. `stats()` prefers this and keeps the
standard APIs only as fallbacks for other hardware. Confirmed on device: bridge reported 54
while `settings get global battery` said 54.

**Do not "fix" a stuck battery reading by reaching for BatteryManager** — that is the road that
produced a tile frozen at 100%. And note the web `navigator.getBattery()` is worse than useless
here: browsers coarsen it against fingerprinting, and it reported a flat 100% against a real 57%,
so it is used *only* when there is no host bridge at all.

### The cursor problem (why `app/` exists)

**`com.tcl.browser` drives pages with a virtual mouse cursor and never forwards arrow keys to the page.**
Every key-driven control in AMBIENT was therefore unreachable in it. Its package exposes only
`BrowsePageActivity`, `HomePageActivity` and player activities — there is no settings activity, so the
cursor cannot be turned off. Adding `tabindex="0"` to every tile did *not* flip it into spatial-navigation
mode either. Do not spend time re-testing this; the wrapper app is the answer, and in it a WebView
delivers `DPAD_*` to the page as ordinary Arrow/Enter events, which is what the shell already listens for.

Pointer support in the app (hover highlights, click opens, `onPick(ctx,i)` on card rows) is retained as a
fallback for any pointer-driven host. Clicks with `detail===0` are ignored — those are synthesized by a
browser from a keypress on a focused element, and `route()` has already handled that key.

### The display trap

Physical resolution is **1920×1080 but density is 320**, so Android halves it: a `width=device-width` page
gets a CSS viewport of **960 × 540**, not 1920 × 1080. A layout with a fixed number of rail slots therefore
clipped roughly half the left/right tiles at that height.

Fixed by `frameGeom()`, which derives the tile size *and* the per-edge slot count from the live viewport
rather than assuming either. Two constraints it encodes and that any redesign must keep:

- **118px is a hard floor, not a preference.** Below it a tile's own contents clip, which trades a visible
  layout bug for an invisible one.
- **Slot counts fall out of the space that is left**, so a short viewport gets fewer tiles per rail instead
  of the same number squeezed under `overflow:hidden`.

Verify against a real screenshot before redesigning — TV browsers sometimes force their own desktop
viewport, which changes the math entirely.

## Architecture

### Card contract (the extension point)

Almost everything is a "card" object registered via `registerCards([...])` near the bottom of `index.html`:

- Required: `id`, `pane`, `render(ctx, data)` → HTML string (or DOM Node).
- Optional: `init(ctx)`, `onKey(ctx, key, held)` (`"up"|"down"|"left"|"right"|"enter"` — return `true` to
  consume; `held` is the auto-repeat flag), `onBack(ctx)` (return `true` if the card climbed its own
  hierarchy, `false` to let the shell leave the card), `onToggle(ctx)` (double-press on the tile),
  `onPick(ctx, i)` (pointer click on row `i`), `onText`, `onInject`, `onScene`, `onTheme`.
- Optional `renderCompact(ctx, data)` → small HTML for the card's rail/overview tile; cards without it get
  a placeholder dash tile.
- Optional `renderFooter(ctx)` → HTML pinned below the scrolling body (`#stage-foot`). The stage is a flex
  column — header and footer fixed, only the body scrolls. MUSIC's scrub bar lives here because appending
  it to `render()` put it under thirteen track rows and off the bottom of the screen.
- `sources: [{key, origin, path}]` declares what the card fetches (see Data layer).
- `pinned: true` cards sit in a fixed frame slot (currently only `clock`), never rotate into the stage, and
  are immune to scene deactivation. `immersive: true` (only `vis`) drops the frame and every label in
  fullscreen, so black blends into the glasses' unlit surround.
- Malformed cards are dropped at registration, never fatal to the rest of the app.

Registered cards: see the `registerCards([...])` call at the bottom of `index.html` — the list
here went stale more than once. `cardClock` is the only pinned one; `cardWifi` (Wi-Fi sign-in)
sits after `cardLaunch`.

### Shell / layout

One dominant centre "main window" surrounded by a bezel of fixed tiles. **The bezel is a launcher, not a
carousel** — every card holds a permanent slot and the highlight moves, so the frame can be learned
spatially. State is two independent values: `stageId` (what the main window shows) and `selIdx` (where the
highlight is), so the highlight can roam without disturbing what's loaded.

Four modes — `bezel` (default), `stage`, `full`, `overview`. See **Controls** below for what the keys do in
each; that section is the authority, since the bindings changed once already.

`frameGeom()` derives tile size and per-edge slot counts from the viewport (see "The display trap"), and
`layoutSlots()` spaces cards evenly around the ring rather than packing them into the first slots —
packed, 10 cards in 18 slots filled the top row and right rail and left the entire left rail and most of
the bottom as fillers, which the highlight skips, so half the bezel was unreachable. `frameCards()` is the
single source of slot order, used for both layout and ◄► traversal, so screen position and key order
cannot drift apart.

All cards refresh on a shared 5s scheduler (`refreshCard`, gated per-card by `refresh` seconds plus
jitter) regardless of which is staged. Note `refreshCard` stamps `card._last` *before* awaiting, so a
failed fetch still consumes the slot — with `weather.refresh = 900` a transient boot-time failure looks
identical to a permanent one for 15 minutes. Physical keydown, pointer events, and phone-companion
messages all funnel through the same `route(k)` / `openCard()` pair.

### Data layer

`ctx.fetch(key)` resolves the card's declared source by `origin`: `"direct"` (fetch as-is, CORS must be
clean — Open-Meteo, open.er-api, CoinGecko, radio-browser.info), `"worker"` (prefixed with the configured
Cloudflare Worker base URL), or `"local"` (`http://localhost:8765`, **stubbed but unimplemented** — the
planned microSD bridge). Every fetch writes through a per-source SWR cache in localStorage
(`cacheGet`/`cachePut`); offline or on failure the last-known-good value is served and an `OFFLINE`
indicator appears. This caching is independent of the service worker.

Note: `adb reverse tcp:8765 tcp:8765` maps the device's `localhost:8765` to this machine — exactly the
transport the `origin:"local"` bridge was stubbed for.

### Audio bus

One `<audio>` element app-wide (`audioBus`), shared by RADIO and MUSIC. CORS-clean sources (`cors:true` —
the SomaFM/Radio Paradise presets and every local track) route through an `AudioContext`/`AnalyserNode` for
real FFT; everything else plays natively, because routing a non-CORS stream through WebAudio would silently
**mute** it, and `getLevels()` returns synthetic motion instead.

Three things here were bugs and are load-bearing now:

- **`latencyHint:"playback"`.** The default `"interactive"` asks for a tiny buffer, and on this hardware
  that produced audible stutter that sounded exactly like a slow network. It is the whole fix.
- **The analyser's top bins are dead.** They carry almost no energy at any real sample rate, so a band
  layout that spans the full array leaves the right of the visualiser permanently high. Bands stop at 78%
  and deflect against a *local* moving average, not the global mean.
- **"Something is playing" is not "my source is playing."** One bus serving two cards means each tile must
  check that the current URL is one of *its own* before claiming it, or RADIO announces MUSIC's track.

`duration()` returns 0 for a live stream (whose real value is `Infinity`), which is also the test
`seekable()` uses to decide whether ◄► scrub or do something else.

### Themes, scenes, companion

`THEMES` swaps palettes via CSS custom properties. `SCENES` composes palette + active cards + staged card
+ per-card `config` delivered through `onScene`; user scenes merge from the `ambient.scenes` localStorage
key.

The glasses generate a 5-char room code and connect to the Worker's `/ws?room=CODE&role=display`;
`companion.html` on the phone connects as `role=remote`. The Worker gives each room its own Durable Object
(`class Room`) that blindly broadcasts to the other sockets. Phone message shapes: `{t:"key",k}` (drives
the same `route()`), `{t:"text",v}` (→ staged card's `onText`), `{t:"action",id}` (`scene.*`, `theme.*`,
`stage.<cardId>`), `{t:"inject",kind,v,target?}` (→ named card, or any card whose `accepts` lists that
kind; `url`→`cardLaunch`). **The room code is pairing convenience, not
authentication** — the Worker's `ALLOW_ORIGIN` var is the actual lock and must be set to the Pages origin.

The relay is also the reliable way to drive the device from this machine: `{t:"key",k}` lands in `route()`
exactly as a real keypress does, where `adb shell input tap` misses the right-hand tiles.

The same Worker serves `/feeds` and `/radio` — server-side fetch and parse, keeping the client CORS-clean.
The `wrangler.toml` template is in the comment block at the bottom of `ambient-worker.js`.

## Installing the app (two grants, or it degrades quietly)

**After every `adb install`, run both of these.** Neither failure is loud, which
is exactly why they need writing down:

```
adb install -r /tmp/ambient-apk-build/ambient.apk
adb shell appops set io.github.instantbook.ambient MANAGE_EXTERNAL_STORAGE allow
adb shell pm grant io.github.instantbook.ambient android.permission.READ_EXTERNAL_STORAGE
```

- **Without the first**, settings fall back from `/storage/emulated/0/AMBIENT/config.json`
  to the app's own external directory — which works, but *is* wiped with the app,
  so every customisation silently becomes disposable again.
- **Without the second**, MUSIC finds nothing at all. It reads the library through
  MediaStore, which needs it.
- Optional third: `adb shell pm grant io.github.instantbook.ambient android.permission.ACCESS_FINE_LOCATION`.
  Purely cosmetic — Android 10+ hides the Wi-Fi network *name* without it, so the
  WI-FI tile says "wi-fi" instead of "WestJet Wi-Fi". Everything else works.

Rebuild first with `bash app/build.sh`; the APK lands in a temp dir outside Dropbox.
A signing-key change requires `adb uninstall` first, and that wipes app data (though
no longer the settings file).

## Controls

The scheme, and the reasoning, since it went through several wrong versions:

| | ▲▼ | ◄► | OK | BACK |
|---|---|---|---|---|
| **Bezel** | move between tiles (spatial) | move between tiles | open card · again = fullscreen | overview |
| **A card** | choose a row | **back to the tiles** | act on the row | **up one level** |
| **RADIO** | choose | ► stars (card consumes it) | play/stop | back to tiles |
| **LAUNCH** | choose | ► arms "remove?" (card consumes it) · ◄ leaves, or cancels if armed | open · **removes when armed** | cancels if armed, else leaves |
| **MUSIC** | choose | back to tiles | play/resume · **twice = pause** | track → album → tiles |
| **anywhere, music playing** | — | **►► (double) = next track** | — | — |
| **Fullscreen** | as the card | **seek ∓10s, ∓3s per repeat held** | card action | leave fullscreen |
| **Overview** | move | move | open | bezel |

Principles worth keeping:

- **Two independent ways out of every card, always.** BACK climbs (`onBack()` returns
  `true` while it still has somewhere to go) *and* ◄► leave. This is not redundancy for
  its own sake — see the trap below.
- **◄► inside a card must not be spent on anything else.** They were briefly taken for
  seeking, and because they were also how you left a card, MUSIC became inescapable the
  moment it owned the audio: the exit a thumb reaches for silently became a
  fast-forward. BACK still worked, which was no comfort. **Do not reassign these keys in
  the windowed view again.**
- **Scrubbing lives in fullscreen**, where there are no tiles to walk back to and BACK is
  the only exit anyway, so the pair is genuinely free. Cards gate it on `mode==="full"`.
- **A single OK never pauses.** It starts or resumes; pausing is a deliberate
  double-press. Pausing by accident while walking a track list was easy, and undoing it
  took another press that reads as "stop".
- **◄► do what the medium allows.** A live stream reports `Infinity` for duration and so
  gets no timeline; inventing one would be a lie.
- **Fullscreen does not cycle cards with ◄►.** Nobody flips between fullscreen weather
  and fullscreen markets.
- **Skip is a DOUBLE ►, and is not disambiguated by a timer.** Waiting ~260ms to learn
  whether a second press is coming would put that lag on every ◄► press while music plays,
  which is most of the time; sluggish tile navigation is the worse trade. The first press
  does its ordinary job and the second skips instead of doing its own - one stray tile move,
  no latency anywhere. Only ► is taken, so ◄ keeps every meaning and the guaranteed way out
  of a card is untouched.
- **Hold = `e.repeat`.** Android sends auto-repeat keydowns, so press-and-hold needs
  no timers and stops the instant the key is released.
- **The staged card gets first refusal on every key except BACK.** Handling ◄► in the
  shell first was a real bug: RADIO's ► could never reach the card.
- **Double-press a tile** runs `onToggle()` — play/pause for RADIO and MUSIC, fullscreen
  for the visualiser. Only cards that define it pay the 260ms disambiguation delay.
- **BACK is the page's, and exit is a long press.** The wrapper used to quit on two BACK
  presses inside 2s. That was safe while BACK only meant "leave", but once it meant "up
  one level", climbing out of MUSIC (track → album → tiles) was two presses well inside
  the window and quit the app. `onKeyDown` now claims the key with `startTracking()` and
  defers to `onKeyUp`, with `onKeyLongPress` doing the exit — a hold cannot be produced
  by navigating. Don't reintroduce a timing-based exit gesture.

## Settings live in a file

`/storage/emulated/0/AMBIENT/config.json`, pretty-printed and MTP-visible so it can be
edited from a computer. localStorage stays the fast working store; the file is the
durable copy — it survives `pm clear` and uninstall, which localStorage does not.

- Mirrored keys are listed in `CFG_KEYS`; adding a setting is one entry.
- **`loadConfig()` must run before anything reads localStorage.** Module-level
  initialisers (`themeName`, the companion room code) take their defaults the moment
  the script parses, so loading any later restores nothing — that bug looked exactly
  like the file not being read.
- The write location is *probed*, not predicted: `canWrite()` on a volume root said the
  microSD was writable when it was not. `writeConfig` walks candidates and keeps
  whichever accepts the file.

## Local media

### Lists must assume thousands of rows

MediaStore on this device returns **8,529 audio tracks / 961 artists**. Both bridge listers once stopped
at a hardcoded 500, which was invisible: no error, no marker, just a library that looked small. Raised to
20,000 in v63 — but uncapping it immediately exposed three things that were free at 500 rows and fatal at
8,000, all of them running on *every keypress*, because a card redraws its whole list on each one:

- **A scan per row.** `_rows()` called `_albums(artist)` for each of 961 artists, and each scanned the
  whole library — ~8M operations, 1,511 ms for one `_rows()` call. Cards must build an **index once**
  (`cardMusic._index()`, keyed on the track array's identity so a rescan invalidates it), never scan
  per row. Watch for `seen.indexOf(x)` inside a `forEach` — that is the same O(n²) in miniature.
- **A JS-bridge call per item.** `_item()` called `hostBridge.mediaBase()` per track, so one `_owns()`
  check made 8,347 synchronous JNI calls. Bridge values that cannot change while the app runs are read
  **once**; ownership is a URL prefix test, not a search.
- **Rendering the whole list.** Use `rowWindow(card, rows, sel)` — it returns only the rows that fit plus
  a margin, holding its start until the selection nears an edge so the list scrolls instead of jumping.
  Rendered rows keep their **absolute** index in `data-row`, which is what `onPick` and the `#st-pos`
  readout address; the readout reads `card._winTotal`, not the rendered count.

Measured on hardware, v63 → v64: **3,722 ms → 19.5 ms per keypress.** The symptom of getting this wrong
is not slowness, it is a list that appears completely frozen.

Two related layout facts: the windowed stage body is **187px — four rows** on this device, which is why
`prefersFull` sends RADIO/MUSIC/VIDEO straight to fullscreen (~16 rows); and ◄► page-jump by a measured
`pageRows()` in browse levels, staying transport only at the level that owns a timeline.

**The same hardcoded 500 came back in the Worker**, which makes this a pattern rather than an
incident. `/tv` capped its parse loop at 500 channels — and it counted while parsing in **file
order**, on a source that arrives *already sorted by name*, so the `out.sort()` after it was a
no-op. The cap therefore did not sample 500 channels, it **ended the alphabet at F**: 946 of the
United States' 1446 channels, 65%, could be neither browsed nor searched, and the user found it
by noticing the list "only goes up to about N". Raised to 3000, which is a sanity bound rather
than a working one (the largest list the card can request is that US 1446).

The general lesson, now paid for twice: **a cap applied to an ordered source truncates the order,
not the importance.** It reads as "the list ends at F" rather than "the list is incomplete", which
is precisely why nobody suspects a cap. When a limit is unavoidable, the count has to be visible —
LIVE TV's header renders `N channels`, so a suspiciously round total is at least *available* as a
tell.


**An ordinary app cannot read a removable volume at all** — not even with All-files
access granted. Direct filesystem scanning found a card full of music completely empty
while a track copied to internal storage appeared instantly. Do not retry that approach.

MUSIC therefore reads **MediaStore**, which indexes every volume, needs only
`READ_EXTERNAL_STORAGE`, and returns real tags (title/artist/album) instead of
filenames. Playback streams by `content://` id through an https URL the app intercepts
itself (`https://ambient.local/media?id=…`), because an https page cannot load `file://`
and a plain-http helper would be blocked as mixed content — the same wall the Greek
radio stations hit. The response carries CORS headers, so **local tracks drive the real
FFT visualiser**. Range requests return a genuine 206, so seeking works.

Browsing is artist → album → track; an artist with one album skips the album level in
both directions. Shuffle sits as three rows at the top of the artist list (all / Greek /
English), each showing its pool size.

**Greek vs English is a folder test, and has to be.** `A:\New Audio` has one `Greek Music`
folder holding 29 artists, with every other artist at the top level — so `RELATIVE_PATH`
matching `/greek/i` is the rule, which is why `listMedia()` returns a `path` field. Do not
try to detect it from the tags: the Greek titles were **romanised to Latin script** in an
earlier pass, so they read as English to any test of the text. A Greek-script check
survives only as a fallback for anything filed outside that folder, and the card shows
"app update needed" when `path` is absent rather than under-counting silently.

### Video over 2 GiB: the WebView cannot reach those bytes, so Android plays them

**A WebView cannot serve byte 2,147,483,648 onward of an intercepted response.** Chromium's
`InputStreamReader::VerifyRequestedRange` takes the size from `InputStream.available()` — an
`int` — and refuses any range that starts beyond it; the native `Skip` also truncates to `int`.
Nothing in `serveMedia` can fix that. Measured on Tomorrowland (2.84 GiB, H.264 1080p): resume
at 1:23:42 played, while any seek past ~1:31:37 (its 2 GiB mark) died with
`PIPELINE_ERROR_READ: FFmpegDemuxer: data source error` — and a failed `<video>` is dead for
good while the OSD keeps printing the times you jump to. That was "the screen went white, the
progress bar moves, nothing plays". Nine of 204 library videos are over 2 GiB.

**A loopback HTTP server is not a way round it** — tested with `adb reverse` and a range-capable
server: WebView 156 refuses an https page's `http://127.0.0.1` media without sending a request
(Local Network Access). Do not retry that either.

So `NativeVideo.java` is a `VideoView` laid over the WebView, reading the `content://` URI
directly. VIDEO sends files ≥ 2 GiB and formats Chromium cannot decode (MKV, AVI) there, and
switches any `<video>` that errors to it at the same position. The page keeps focus and every
key; it drives the player through `nvPlay / nvCmd / nvState / nvOsd`, and the OSD is a native
`TextView` because nothing the page draws can appear over a SurfaceView. Load-bearing details:

- **Position is only reported once prepared.** Before that `getCurrentPosition()` is 0, and a
  saved position under a minute is *deleted* — the film would forget its resume point on open.
- **`OnErrorListener` returns true**, or VideoView raises its own dialog and steals focus.
- **`onPageStarted` stops the native layer.** A reloaded page has forgotten the film, and
  nothing would ever close the overlay.
- **`screencap` cannot see it.** Amlogic composites the decoder on a hardware video plane
  (`HWCVIDEO` in `dumpsys SurfaceFlinger`), so a screenshot shows a black letterbox while the
  film is plainly on the glasses. Verify via `nvState()` and SurfaceFlinger, not the PNG.

**Never test an intercepted media URL with `fetch().arrayBuffer()`.** The WebView streams the
body to EOF whatever range was asked for, so the renderer tried to buffer 3 GB and died — and
with no `onRenderProcessGone` handler that killed the whole app. The handler now rebuilds the
WebView instead (`recoverRenderer`), but test with a muted, off-screen `<video>` over CDP:
`adb forward tcp:9333 localabstract:webview_devtools_remote_<pid>`, `Runtime.evaluate`.

Separately, `Tomorrowland_1080.mp4` is itself truncated: its `mdat` claims 1,015,808 bytes more
than the file holds — an interrupted copy that costs the final seconds, nothing more.

### Wi-Fi sign-in (WI-FI card, `Net.java`)

Android hands a captive portal to `com.android.captiveportallogin`, a touch-only WebView this
remote cannot drive. The WI-FI tile shows ONLINE / SIGN IN / NO NET from a plain-http probe of
`generate_204` (a redirect *is* the portal; its `Location` is the sign-in page), and SIGN IN
opens that page in AMBIENT's own WebView, which has spatial navigation and the air-mouse
cursor. AMBIENT also registers for `android.net.conn.CAPTIVE_PORTAL`, so Android offers it as
the sign-in app — pick it with "always".

- **`usesCleartextTraffic="true"` is required.** Targeting API 28+ blocks plain http in both
  `HttpURLConnection` and the WebView, and a portal is found and entered over http by design.
- **Certificates and the 2024 clock.** When the clock is provably wrong (earlier than
  `BuildLocal.BUILT`, the APK's build time) *and* the WebView's only complaint is the date,
  `onSslError` fetches the chain and validates it in full — anchors, signatures, host name,
  the same leaf the WebView saw — at the time from the probe's HTTP `Date` header. Anything
  else is cancelled exactly as before, and once NTP lands none of it runs. The Date header is
  unauthenticated; the exposure is reviving a certificate that expired after the APK was built,
  only while the clock is wrong — accepted, against a sign-in page that cannot load at all.
- **Location strings are filtered to http(s).** The portal chooses them, and
  `loadUrl("javascript:…")` would run inside AMBIENT with the bridge attached.
- The process binds to the Wi-Fi network only when it is not already the default (as
  CaptivePortalLogin does), and unbinds on validation, loss, or returning home.

### VR controls — POINT and LOOK on 360 / VR pages

**The glasses have no sensors** (confirmed by the user); the LSM6DSR is in the handheld box. So
nothing here is head tracking.

**The first version was wrong, and the user said why.** It had the box steer the view all the
time: hard to control, and it swung the page's main panel off the glasses. On a headset-style
app the content is panels *in front of you*, and the job is pointing at them, not looking around.
So a VR page now gets two modes:

| | box | OK | hold OK | ◄► | ▲▼ | BACK | shortcut |
|---|---|---|---|---|---|---|---|
| **POINT** (default on a 3D app) | moves the dot; the view holds still, centred | click at the dot | then move: up/down = scroll (wheel at that spot), sideways = turn | turn 30° (held: smooth); **in a room: previous / next model** | wheel-scroll the panel under the dot | swing back to straight ahead; **in a room: All Models, then back to the model**; else the page's BACK | → LOOK |
| **LOOK** (default on a plain 360 viewer) | turns the view, eased, dead zone | click the reticle in the middle | — | turn 30° | scroll | straight ahead | → POINT |

Two quick shortcut presses switch the VR controls off/on by hand (the second undoes the first,
the double-► rule); that choice is remembered per site in its own localStorage (`__ambLook`
`'1'`/`'0'` — `'0'` also stops auto-detect there).

- **Detection, no per-URL setting:** a page that subscribes to the orientation sensor *and*
  draws a canvas over 40% of the screen; a known viewer's markers (A-Frame, Pannellum, krpano,
  Marzipano, Photo Sphere Viewer, YouTube's spherical player); or a react-three-fiber
  OrbitControls whose camera stands inside the scene (target ≤ 1.5 away, or inverted drag).
  A listener alone is not enough — ad scripts listen too. Auto-off needs three misses in a row.
- **Headset-first sites never read the sensor.** The site this was built for is a
  react-three-fiber WebXR app that falls back to drei `OrbitControls` (inverted
  `rotateSpeed`, target 1m ahead) and contains no orientation code. `LOOK_HOOK` registers a
  minimal **React DevTools hook** to catch committed roots; the page script finds the r3f store
  (`root.containerInfo.getState`) and the OrbitControls in its fiber tree and calls
  `setAzimuthalAngle` / `setPolarAngle` (azimuth + = left, polar = π/2 + pitch). Its
  `.enabled` flickers off while the site drags something, so detection ignores it and writes
  skip it. Orientation viewers get synthesised `deviceorientation` (alpha = turn, beta = 90 +
  pitch) plus a consistent `devicemotion`, as a phone held upright would send.
- **A 3D app raycasts its pointer from `pointermove`**, never from mouse events, so the
  cursor's `hover()` now fires a synthetic `pointermove` too, and a click refreshes it first.
  Without that a click on the canvas lands wherever the site's pointer last was.
- **Hold OK on a 3D app: the first clear move decides** (12px). Up/down sends wheel events at
  the spot OK went down; sideways turns the view directly (same rate a real drag had: 200px →
  33°). It used to be a real finger drag, and on the site that only ever turned the scene —
  its orbit takes every touch — so the channel list could not be scrolled by hand. Telling a
  panel from empty space was tried and abandoned: the site runs its own pointer system
  (r3f's `internal.hovered` stays empty), its panels are built outside React, and
  see-through planes sit in front of the video, so a raycast cannot tell either.
- **Elsewhere the drag is a real touch, gated natively.** Synthetic pointer drags cannot
  drive OrbitControls (`setPointerCapture` throws on a fake pointerId). `dragStart/dragMove`
  are honoured only while OK is *physically* held (`okDownNow`, tracked in
  `dispatchKeyEvent`), and the wrapper lifts the finger itself on OK's key-up. The finger
  travels **half** as far as the dot (`DK`).
- **A 3D app's buttons are pressed by name.** They are not DOM elements, but its React tree
  holds them with their props, and this site names every one (`…PrevModel`, `…NextModel`,
  `…AllModels`, `…BackToModel`, `Force2DModeToggle`, `RefreshStreamButton`). `siteBtn(re)`
  finds a mounted, displayed one and calls its `onClick`. The handlers ignore their argument.
  The list opens *over* the room (same address) and All Models pressed again leaves it open,
  so BACK alternates, remembering what it did last in this room — nothing exposed says
  whether the list is open.
- **The site's standing banners are hidden** while VR controls run: "not seeing it in VR?
  use a supported headset" (body class `not-supported`, from `navigator.xr` being absent —
  nothing can satisfy it) and the "left-click & drag to look around" hint. Matched by text
  (`NAG_RE`), hiding the nearest absolutely/fixed positioned ancestor.
- **Black picture with a healthy stream.** About a minute into a room the picture went black
  while the `<video>` played on: a 2D copy of the frame had the picture, a fresh WebGL upload
  too, but the site's three.js `VideoTexture` was stuck at one `version`. It refreshes only
  from `requestVideoFrameCallback`, and that chain dies on this box (the decoder drops ~70%
  of 2880×1440 frames). `vtKeep()` finds every VideoTexture in the r3f scenes and sets
  `needsUpdate` while one is stalled and its video playing — **only when a new frame has been
  shown** (`getVideoPlaybackQuality`, shown = total − dropped) — and stops as soon as the
  callbacks advance it themselves.
- **The frame callback is capped at 30/s while VR controls run** (`LOOK_HOOK` wraps
  `requestVideoFrameCallback`; each callback at most every 30ms, tracked per callback, a
  skipped frame re-arms it). Asked for as "every second frame". **Measured, it barely
  matters:** in a 2880×1440 60fps room the decoder decoded 52 frames/s but only **14/s**
  reached the page (`getVideoPlaybackQuality`: shown = total − dropped) and the scene copied
  13.8/s — already under the cap. The page never saw 60, so halving it cannot relieve the
  decoder; what fails is the decoder keeping its buffers filled at 1440p60, which no page can
  slow. The cap stays as a limit for rooms that do deliver more.
- **60fps VR feeds are switched to 2D — the user's choice** (smooth flat video over choppy 3D
  with a crash every few minutes). `fpsCheck()`: a stereo frame (width/height ≥ 1.9; flat
  feeds are 16:9, so a room already in 2D is never toggled back) decoding over 40 frames/s
  for 3s → the page's 2D toggle, once per room, sharing `feedDone` with the failed-feed rule.
  A 60fps feed decodes ~52/s here (the box falls behind), a 30fps one ≤30. Verified on the
  device across three rooms; one was flipped back to VR by hand and measured 52.9/s, which
  confirmed it. A room whose VR feed fails to start goes to 2D by the failed-feed rule first.
  Not handled: a room offering BOTH a 30fps and a 60fps VR feed at one height, where the site
  picked the 60 — it goes to 2D rather than to the 30fps VR feed.
- **White screen, sound still playing = the WebGL context was lost.** The first `vtKeep`
  copied every 33ms whether or not a frame had arrived. After minutes of a 1440p60 room
  (the video erroring and recovering every 5–10s) the decoder's buffers ran out
  (`image_reader_gl_owner: no buffers currently available`, then `Failed to get the hardware
  buffer`), the copy failed as `GL_OUT_OF_MEMORY: glCopySubTextureCHROMIUM: source texture
  dimensions too big`, and Chromium dropped the context. Read the app's logcat
  (`--pid`) for those lines. Copying only new frames did **not** stop it: it recurred in
  another 60fps room with the gentler copy, so this is the box's limit on 60fps VR feeds,
  and the answer is recovery. After a loss, new contexts come back `null`; a reload restores
  WebGL, but **not straight away** — the first recovery reloaded after 1.5s and the site
  came back with no 3D scene at all (canvas stuck at 300×150), because Chromium refuses
  WebGL for a while after a real loss. A forced `WEBGL_lose_context` does not trigger that
  block, which is how the 1.5s version passed its test. Now: wait ≥10s, then until a test
  context can be made (give up waiting at 60s), skip it if `webglcontextrestored` fires,
  at most once a minute (`sessionStorage.__ambGlRecover`); for 30s after the reload the
  page's visible "Enter VR" button is clicked so the user lands back in the room.
- **Feeds this box cannot decode.** Each room publishes its own feeds (the site's broadcast
  API: `vrSettings.presets`, `settings.presets`). Some offer ONE VR feed, 2160p at 60fps from
  a 5760×2880 camera; the box cannot decode it and the site shows "couldn't load stream" and
  empties the `<video>`. The same room's flat feed (1080p/720p) plays fine on a curved screen.
  `feedCheck()`: a VR page's video failed for 3s → press the 2D toggle, then the refresh
  button (switching alone does not restart a dead player), once per room. The default
  quality is Auto, which lets ABR climb to 4K on a fast link; the site's own saved Quality
  preference (`localStorage.resolutionSettings`, `selectedHeight`) was set to 1440 on the
  device — a site setting, not app code, so a wipe of the app's data resets it.
- **The view is read back, not remembered.** The site turns the camera itself on a drag, and
  BACK trusting its own last write read a dragged-away view as centred and *left the room*;
  ◄ jumped to 30° instead of turning on from 66°. `vSync()` reads the real angles before
  every turn and BACK. `orbitFind()` rescans every 3s even once found, since opening a room
  can mount a new control, and a new control's starting angle is its straight ahead.
- **A busy page turns a tap into a long press.** Chromium will not hand the page the finger-up
  until it has answered the finger-down, so on the splash, with the 3D scene still building,
  the up of a 60ms tap arrived **2.4s late**: the browser called it a long press, selected
  "Enter" with the Copy/Share bar and cancelled the click. For 4s after one of our taps, and
  all through a held drag, `selectstart` and `contextmenu` are refused, and a tap that became
  a long press is finished with a click at the same spot. This applies on every page, not
  just VR ones. It is intermittent (first OK after a load), so a clean run proves nothing.
- **LOOK's feel:** turning is the gyro rate about the world vertical (any holding angle
  works), the dead zone (0.05 rad/s) gates rather than subtracts, output is eased with a 0.1s
  time constant, and up/down stops at 45°. Pitch is pulled toward gravity and cannot drift.
- **`LOOK_HOOK` runs from `onPageStarted`**, again at 40/120/300/700ms, and ahead of
  SPATIAL_NAV. The repeats are load-bearing: on a reload the first call can land in the
  *outgoing* document, and the site came back with `__ambRoots` empty — the React hook must
  exist before React loads, so nothing could be found afterwards and VR controls never
  started (banners back, remote in highlight mode). The hook is idempotent
  (`__ambLookHook`). It usually wraps the viewer's `addEventListener`. It drops Chromium's own all-null orientation event,
  which tells a viewer "no gyro", and every trusted one while VR controls run.
- VR controls turn a remembered cursor off on entry: cursor mode is restored per site and
  owned the box's motion, which silently paused the first version. Player mode is skipped on
  a VR page — there the playing `<video>` is the raw flattened frame.
- **Testing without the box:** `vr_sim.js`-style — run `LOOK_HOOK` + `SPATIAL_NAV` in jsdom
  against a fake OrbitControls, a fake `AmbientHost` IMU and synthetic keys (49 checks). On
  the device over CDP, wrap `window.AmbientHost` in a Proxy whose `motion()` adds fake values,
  and read the camera. POINT's dot is **tilt**, read from gravity, so fake `ax` (not a gyro
  rate, which the gravity filter pulls back) and wait ~3s for it to settle before clicking:
  a click sent early landed on the next tile. `adb shell input swipe` is a real drag for
  testing how a site answers one; a held OK cannot be faked, because `sendevent` to the
  remote's device is refused by SELinux. The A-Frame panorama example
  (`aframe.io/aframe/examples/boilerplate/panorama/`) is a neutral orientation-path page.
- **Verified on the device** (the site this was built for): splash button clicked, the site's
  hover follows the dot, OK on a tile opens the room, ▼ scrolls the grid, ◄ turns 30° and
  brings the side menu into view, BACK recentres after a drag and then goes back a page,
  room → BACK → grid.
- Build note: `MSYS_NO_PATHCONV=1` (needed for `adb shell` paths under Git Bash) **breaks
  `app/build.sh`** (`res.zip: cannot find the file`), and makes adb read `/tmp/...` literally.
  Set it only around adb shell calls.
- **Limits:** WebXR "Enter VR" is not in WebView at all; events reach the top frame only, so
  an embedded cross-origin 360 player may not respond.

### The reader, and reading the source file before blaming the renderer

LIBRARY reads `AMBIENT/books` on **internal** storage (the removable-volume wall
again) a **page at a time**. Reading the Cooper Plato whole hit the 4M character
cap — silently truncating it — and cost 10.2s of blocking bridge time; its EPUB is
1834 spine items of ~3KB, one per printed page, so the page was already the natural
unit. A turn is now milliseconds whatever the size of the book and "go to page" is a
spine index rather than a guess. A `.txt` has no pages of its own and is cut into
equal ones on a word boundary.

Three "the reader is broken" reports turned out, on measurement, to be two facts
about the files and one about the device. **Measure the source before changing the
renderer** — it was the whole of the work each time:

- **The Cooper Plato genuinely has no paragraphs.** Every one of its 1832 pages is a
  *single* `<p>` with no classes — 2693 characters, and the book contains **zero
  `<br>` tags and zero newlines inside any paragraph**. Archive.org's EPUB export
  collapses each printed page into one block; its own stylesheet says
  `p {text-indent: 4em}`, so the producer meant one `<p>` per paragraph and emitted
  one per *page*. Nothing on the device can recover what is not in the file. The
  device-side `_fmt()` therefore breaks on `[A-Z]{3,}:` speaker labels and nothing
  else, which is all the flat text affords — and is why a four-paragraph speech
  still reads as one block. **Do not break on sentence ends** (18.2 a page) — that
  fabricates paragraphs the book does not have. The real fix is `tools/pdf2epub.py`
  below.
- **Half of "a wall of text" was the measure.** A 960px line of 15px text runs to
  ~110 characters, about double comfortable. The column is capped at `34em`.
- **`flatten()` broke table rows but not table cells**, so a two-column contents
  table read `IVenice in Venice`. A cell end is a **gap**, not a line break —
  breaking there splits the row into alternating numerals and titles instead.
- **`pg3400` is not a book.** Its five spine items are a cover, an index of works, a
  contents listing, the Gutenberg licence and a back stub: Gutenberg's *catalogue*
  volume, which links out to the actual works. There is no prose in it. Check a
  download's spine before debugging why it shows nothing.

### `tools/pdf2epub.py` — paragraphs are geometry, not text

A scanned book's paragraphing survives in the PDF text layer as **coordinates**, so
the converter rebuilds an EPUB with real `<p>` tags by measuring line positions
rather than guessing from prose. On the Cooper Plato: 1831 pages, **44,539
paragraphs**, 2.8 MB, roughly 15 minutes. Four things it learned the hard way, all of
which produce *plausible* garbage when wrong:

- **The column must be per page.** The book's median left edge is 33pt while page
  900's is 6pt — the scan is not uniformly aligned — so one global column finds zero
  indents on half the book.
- **And it must be the GAP between clusters, not a median or a mode.** Which cluster
  is bigger flips with the material: page 305 is 26 indented lines against 18 body
  ones, so the median *is* the indent and the threshold lands above everything,
  yielding one 2113-character block. The gap between the two clusters is stable
  whichever way the ratio falls.
- **"Previous line was short" is a fallback only.** Alongside indentation it
  double-counts, because in a dialogue every turn both ends short *and* indents —
  that gave 37.6 paragraphs a page against a true ~24.
- **Frequency cannot canonicalise OCR names.** The errors are *systematic*, so a
  misreading repeats until it outvotes the truth: `VISTROR` appeared 162 times beside
  `VISITOR`, `POTUS` 107 times against the correct `POLUS` twice, and `CRITIAS` — a
  real, separate character — was being folded into `CUINIAS`. The authority is a
  fixed `CAST` list instead; a name already in it is never remapped, ties are left
  alone, and doubled letters are collapsed first (that alone fixes `THEAETETUUS`,
  `SOCRATEES`). 97.7% resolve globally; a page-context pass takes the stragglers,
  since a page only has two or three speakers on it. **Only the label at the head of
  a paragraph is ever rewritten — never a word of the prose.**

**The EPUB it writes must use DOUBLE-quoted XML attributes.** `epubSpine()` matches
`full-path="([^"]+)"` and `attr()` matches `key="([^"]*)"` with regexes, so
single-quoted attributes — valid XML — leave the device with an empty spine and a
book of zero pages. This was caught in verification, not on the device.

### There is no PDF viewer on this device — the app renders them itself

`pm query-activities --brief -a android.intent.action.VIEW -t application/pdf`
answers **"No activities found"**. Nothing is installed that can render one, so the
`openBook` hand-off could never have worked and no amount of intent-tuning would
have fixed it.

`android.graphics.pdf.PdfRenderer` is in the **framework** — no dependency, which
matters in a project with no build system — and works a page at a time, matching the
reader's existing unit. A page comes back over the bridge as `IMG:<data uri>`,
because PdfRenderer **rasterises rather than extracting text**; the card shows it as
an `<img>` and, since a rendered page cannot reflow, offers a zoom. Two things that
are load-bearing:

- **Erase the bitmap to white first.** PdfRenderer draws ink only; an unfilled
  bitmap leaves the paper transparent, which reads as a black page.
- **Cache the renderer** (keyed `name:length`, like the EPUB spine). Reopening a
  `ParcelFileDescriptor` per page turn is the same mistake as re-parsing the OPF.

### SCANNER — public-safety radio is a queue of calls, not a stream

`cardScan` reads **OpenMHz** (`api.openmhz.com`), a volunteer network of receivers that decode
trunked P25/DMR systems and publish each transmission as a finished file. So a scanner here is a
queue of discrete calls, which suits this device better than a stream would: no dead air, no HLS
(which this WebView cannot play natively), every URL already https so nothing is blocked as mixed
content, and a call is a ~20s / 86KB m4a that starts instantly instead of a buffer that must fill.

Measured before building, and each fact decided something:

- **462 systems, 380 active**, and a call fetched **12 seconds** after it was transmitted — so
  near-real-time is achievable without a stream.
- **The API sends `Access-Control-Allow-Origin: *`**, so it is a plain `direct` fetch with no
  Worker in the way. **The media host sends no CORS header at all**, so calls are marked
  `cors:false` — routing a non-CORS source through WebAudio *mutes* it, so they play natively and
  cannot drive the real FFT. Do not "fix" this by marking them `cors:true`.
- **The API answers a client with no browser User-Agent with a 403 Cloudflare challenge.** From
  the WebView the UA is a real browser's and it does not. If it ever starts failing, that is the
  first thing to check — and the card says "no network (or the API refused this client)" rather
  than pretending to know which.
- **Coverage is US, Canada and Australia** (11 international systems). That is not a gap in the
  card: most of Europe moved public-safety radio onto encrypted TETRA years ago, so there is
  nothing to receive. Every "worldwide scanner" app is really a North American one.

Three invariants that are load-bearing, all verified against the live payloads with a stubbed
harness before deploying:

- **Starting a scan joins live traffic**, marking the returned backlog as heard and playing only
  the newest — otherwise opening a busy system replays the last hour.
- **Advance is OLDEST-unheard-first**, not newest. Playing the newest would run a conversation
  backwards.
- **The poll runs while SCANNING, not only while staged.** PODCASTS gates its poll to the stage
  because nobody asked for that traffic; here the user is listening right now, and a scanner that
  stops finding calls when you glance at another tile is broken rather than polite. 15s, because
  OpenMHz is free and volunteer-run and an active system produces a call roughly every 20s.

`►` stars a system in one press and arms removal in two, the same trade LIVE TV settled on.
Double-pressing the tile starts and stops the scan without entering the card.

## Where things stand

### Asked for, not yet built

- **MARKETS symbols from the companion.** Its instruments are hardcoded in `sources`
  (open.er-api CAD base, CoinGecko bitcoin/ethereum), so changing them means editing the
  card. The mechanism to fix it already exists and is unused here: the companion's
  `{t:"inject",kind,v,target?}` channel routes to any card whose `accepts` lists that
  kind, which is how LAUNCH takes URLs from the phone. MARKETS wants `accepts:["symbol"]`,
  an `onInject` that appends to a user list in `ctx.storage`, and its `sources` built from
  that list rather than being a literal. The list then rides `config.json` like the radio
  favourites, so it survives a wipe.

Still open from the original ten-step spec (`SETUP.md`): step 5's *editable* half — the
radio list and scenes were meant to become `/AMBIENT/`-editable and never did (the
`origin:"local"` bridge is still a stub, though `config.json` covers most of the need) —
and all of step 10, the travel cards (journey, phrasebook, docs, offline maps). The v11
design notes also shortlisted word-of-the-day and on-this-day for the spare bezel slots.
`/AMBIENT/` on the card has `movies/ photos/ podcasts/ soundscapes/ docs/ maps/` with no
card behind them; SOUNDSCAPES and PODCASTS are the cheap ones, since MediaStore already
indexes both.

### Provisioning after a wipe

Mostly automatic now. The Worker URL is compiled into the APK from `app/worker.url`
(gitignored, so it is never published) and injected on load, and everything else is
restored from `config.json`. A wipe costs nothing but the two permission grants above.

Screenshots: `adb shell screencap -p /sdcard/x.png` then `adb pull` — never pipe
`adb exec-out screencap -p` through a PowerShell `>` redirect, it corrupts the PNG with
a BOM. `adb shell input tap` is unreliable on the right-hand tiles; drive the device
with arrow keys, or over the companion relay (below), which is deterministic.

**Check before driving the device.** If the user is using it, scripted keypresses and
`am force-stop` land on top of whatever they are doing — and their keypresses will look
like your results.

### The shortcut ("rocket") button IS usable — unlike the assistant one

It emits **`KEY_COPY`** at the input layer (confirmed with `getevent`, with a d-pad press captured
alongside as a control). The system consumes that to *launch AMBIENT* — so it never arrives as a
key — but because the activity is `launchMode="singleTask"`, pressing it while AMBIENT is already
in front delivers **`onNewIntent`**. That makes it a spare hardware button the app can read without
claiming a keycode, which is exactly what `KEYCODE_ASSIST` could never be.

It drives the **playback lock**: while a video plays it toggles `keyLock` in the page, which
swallows physical keys (with an on-screen flash, since silence reads as a crash). The phone
companion still works, holding BACK still exits, and the lock clears itself when playback stops —
three ways out, none of them the accidental d-pad nudge the lock exists to ignore.

**Two traps, both of which cost time here:**

- **`adb shell am start` is NOT equivalent to the button.** The system answers it with *"Activity
  not started, its current task has been brought to the front"* and delivers **no intent**, so the
  feature tests dead over ADB while working perfectly in the hand. Only a real press proves it.
- **The page can never see this key.** The WebView maps no DOM key event to `KEYCODE_COPY`, so no
  amount of listening in JavaScript will catch it. `onKeyDown` keeps a `KEYCODE_COPY` branch as
  insurance for other hardware, but on this device it never fires.

### The assistant button

The remote's voice button sends `KEY_ASSISTANT` → `KEYCODE_ASSIST`, which **the system intercepts** — it
never reaches the app, and only `com.google.android.katniss` handles `ACTION_ASSIST`. Answers from that
button come from Google, not Claude. `KEYCODE_VOICE_ASSIST` and `KEYCODE_SEARCH` are *not* intercepted.

Voice-to-Claude already works without any of that: the leanback IME has built-in dictation, so
**CLAUDE tile → OK → ▼ → hold the mic → speak**. Note that even if AMBIENT became the assist app, speech
recognition would still be Google's (`voice_recognition_service`) — only the answering model would change.

To point the button at AMBIENT it would need an `ACTION_ASSIST` filter plus `RECORD_AUDIO`/`SpeechRecognizer`,
and these settings changed (which replaces Google Assistant device-wide). Restore values:

```
settings put secure assistant                 com.google.android.katniss/.search.serviceapi.KatnissVoiceInteractionService
settings put secure voice_interaction_service com.google.android.katniss/.search.serviceapi.KatnissVoiceInteractionService
```

## Visual language

The frame stays monotone HUD; color is reserved for carrying data meaning — `tempColor()` (cold-blue →
hot-red), `wxIcon()` (condition → icon+color), `srcColor()` (stable hash → per-source identity color), and
up/down deltas on markets. Keep new cards on that split: quiet frame, colorful data. Don't introduce new
chrome colors.

### Tiles are instruments, not shrunken cards

`renderCompact()` must say what the card is **holding**, never show a slice of its content. Tiles are
118px squares: a headline, a reply, or a wrapped price gets guillotined mid-word and is useless as a
glance. Build every tile from `face(value, label, {color, dots})` — one short value, one label, optional
identity dots — which clamps every text run so nothing is ever cut mid-word. Word-shaped values step down
a size automatically (`.tv.sm`) rather than ellipsising. Counts, states and identity dots are the
vocabulary: `12 / from 2 sources`, `11 / stations`, `READY / room 5ND2Z`. The full content belongs on the
stage. `tileTitle` lets a card keep a rich stage header while the tile shows something that fits.
