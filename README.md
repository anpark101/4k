# StreamFix — a Cloudstream-style player that fixes “bad HTTP 2004” & buffering

You were getting `ERROR_CODE_IO_BAD_HTTP_STATUS(2004)` and constant buffering from the
**4KHDhub** (and similar) extensions. That error is **not** your internet — it is Cloudstream’s
built-in player (ExoPlayer) being handed a video link it can’t open. The real video files live on
hosts like **hubcloud / hubstream / hblinks / pixeldrain**, which often **require a
`Referer`/`User-Agent`**, block range requests, sit behind **Cloudflare**, or hand out **links that
expire after a few minutes** → the player gets a `403` → reported as `2004`. Buffering is the same
family of host/player problem.

StreamFix is a real Android app (installable APK) whose player **copies Cloudstream’s display
features** (full subtitle styling, gestures, skip, resize, lock, quality, speed) and **fixes the
errors** by injecting the required headers, retrying, and (optionally) routing stubborn hosts through
a proxy. Crucially, when Cloudstream opens StreamFix as an **external player**, StreamFix applies
**Cloudstream’s own computed headers** to the link — which is the real cure for the 403 → 2004.

> **Cinetmdb** is not present in the repo you linked (`plugins.json` has no such entry), so there is
> no compiled file for it here to patch. The player fix applies to *any* source, including Cinetmdb,
> if you hand it the link.

---

## Get the app (built automatically on GitHub)

The APK is compiled and signed by GitHub Actions on every push. Download it from the release:

**→ Direct download (tap on your phone): https://github.com/anpark101/4k/releases/download/streamfix-latest/app-release.apk**
(release page: https://github.com/anpark101/4k/releases/tag/streamfix-latest)

1. On your phone, tap the direct-download link above to save `app-release.apk`.
2. Install it (allow “Install from unknown sources” when prompted). It installs over the old
   StreamFix as an update.

## Open StreamFix from Cloudstream (the StreamFix extension)

Cloudstream does **not** show every video app — it only lists a fixed set of players (VLC, MPV,
Just Player, …). So StreamFix comes with its **own Cloudstream extension, “StreamFix Player”**, which
adds **“Play in StreamFix”** to Cloudstream. The StreamFix app hosts this extension itself, so you
don’t need any other website.

**One-time setup (about 1 minute):**
1. Open **StreamFix** → tap **“＋ Add StreamFix to Cloudstream”**. The repository link
   (`http://127.0.0.1:41641/repo.json`) is copied for you → tap **Open Cloudstream**.
2. In Cloudstream: **Settings → Extensions → “+” (Add repository)** → paste the link into
   **Repository URL** → **Add**.
3. Tap the new **StreamFix** repository → download **StreamFix Player**.
   (Keep StreamFix open in the background until this finishes.)
4. *(Optional, recommended)* **Settings → Player → Player** (the default player / “video player”)
   → choose **Play in StreamFix**. From then on, tapping an episode opens StreamFix directly.

**Every day:** pick a movie/episode → choose a source → **Play in StreamFix** (or long-press an
episode to pick it from the list).

What the extension sends to StreamFix, unlike Cloudstream’s VLC/MPV option:
- the **headers** each link needs (Referer / User-Agent / Cookie), which are what stop the
  403 → “bad HTTP 2004”;
- **all subtitles** Cloudstream found (picked automatically in your language, styled with your
  StreamFix subtitle settings);
- **every backup source**. If one fails, StreamFix **switches to the next by itself**. You can
  also switch by hand in the CC/tracks sheet → *Sources*;
- the **resume position**.

**No extension?** If your Cloudstream has the **“Play in m3u8 player”** option, choosing it also
offers StreamFix in Android’s “Open with” list (headers can’t be sent that way, but the backup
sources are).

**Auto-updates (optional):** the extension is also published on the release page
(`repo.json`, `plugins.json`, `StreamFixPlayer.cs3`). Those links only work in Cloudstream if this
GitHub repository is **public**. If it is public, you can add
`https://github.com/anpark101/4k/releases/download/streamfix-latest/repo.json` as the repository
instead, and Cloudstream will update the extension by itself.

If a particular host still won’t play (for example an unusual video format), tap a different
source, or use the **↗** button to send it to VLC / MX Player.

---

## Use it directly (no Cloudstream needed)

Open StreamFix from your app drawer:
- **Paste link** chip → paste a hubcloud / hubstream / pixeldrain / m3u8 / mp4 link → Play.
- **Try the demo player** to confirm playback works on your device.
- ⚙ Settings → Proxy base URL: if you run the included Node proxy (see below) on your Wi‑Fi, set it
  here to unlock in-app 4KHDhub browsing and the most reliable playback of protected hosts.

---

## What was copied from Cloudstream’s player (display parity)

- **Subtitles**: font family, size, text color, outline color, per-line background box, wider window
  box, edge type (none / outline / shadow / raised / depressed), elevation from bottom, bold/italic,
  9-position alignment, sync offset (±), and a **live preview** — all in Settings → Subtitles (CC).
- **Chrome**: top bar (back / title / CC / lock), bottom bar (play, time, speed, quality, resize,
  external, fullscreen), seekbar with buffered range, center tap/double-tap ±10s, swipe
  volume/brightness, lock, **Skip Intro**, auto-hiding controls, resume-from-position.

## Why this fixes the errors

| Symptom | Cause | StreamFix fix |
|---|---|---|
| `bad HTTP 2004` | Host returns 403 (missing `Referer` / expired / Cloudflare) | Injects `Referer`/`UA` on HLS; when opened from Cloudstream it reuses Cloudstream’s own headers; proxies MP4 through the server; auto-retry via proxy |
| Buffering on good Wi‑Fi | Weak buffering config / abrupt quality drops | Configurable buffering presets + stable ABR estimate |
| Link works then dies | Time-limited host link | “↗ Open in external player” (VLC/MX) |

---

## Project layout
```
app/         the web player (HTML/CSS/JS, vendored hls.js, manifest, service worker)
android/     the native Android app (WebView player, built-in header/CORS proxy, extension host)
cloudstream-extension/   the “StreamFix Player” Cloudstream extension (adds “Play in StreamFix”)
server/      optional Node proxy + 4KHDhub scraper (zero deps; enables in-app browsing)
dist/        generated standalone streamfix.html (also bundled into the APK assets)
build-standalone.js   inlines app/ into dist/streamfix.html
.github/workflows/build.yml   builds the extension, bundles it into the APK, signs + publishes
```

### Rebuild the standalone HTML / APK locally
```bash
node build-standalone.js                 # -> dist/streamfix.html
# copy to the app assets, then build with Android Studio / gradle:
cp dist/streamfix.html android/app/src/main/assets/streamfix.html
cd android && ./gradlew assembleRelease  # needs Android SDK
```
