# StreamFix — a Cloudstream-style player that fixes the “bad HTTP 2004” error & buffering

You were getting `ERROR_CODE_IO_BAD_HTTP_STATUS(2004)` and constant buffering from the
**4KHDhub** (and similar) extensions. That error is **not** your internet — it is
Cloudstream’s built-in video player (ExoPlayer) being handed a video link it can’t open:

- The real video files live on hosts like **hubcloud / hubstream / hblinks / pixeldrain**.
  Those hosts often **require a `Referer`/`User-Agent`**, block range requests, sit behind
  **Cloudflare**, or hand out **links that expire after a few minutes** → the player gets a
  `403` → ExoPlayer reports it as `2004`. Buffering is the same family of host/player problem.

StreamFix is a small phone-friendly web app (installable like an app) that plays those same
links but **does it right**: it injects the required headers, retries, routes stubborn hosts
through an optional proxy, and has a proper buffering config. If a host is still impossible,
one tap sends the link to **VLC / MX Player**.

> Note: **Cinetmdb** is not present in the repo you linked (`plugins.json` has no such entry),
> so there is no compiled file for it to patch. The player fix below applies to *any* source,
> including Cinetmdb if you paste its link.

---

## Quick start (no computer needed)

1. Open the StreamFix app (your preview / installed PWA).
2. Tap **“▶ Try the demo player”** — if video plays, the player itself works on your phone.
3. To watch something from 4KHDhub:
   - **Easiest:** in Cloudstream, long-press the source → **“Copy link”** (or use any link
     grabber), then in StreamFix switch to the **“Paste link”** chip and paste it. Tap play.
   - The player injects headers + retries, so the `2004` goes away. If a host still blocks it,
     tap the **↗** button to open it in **VLC / MX Player** (guaranteed to play).

---

## Full mode: browse 4KHDhub inside StreamFix (optional, needs a tiny server)

Because phones can’t scrape `4khdhub.dad` directly (browser security), we include a tiny
zero-dependency Node server that does the scraping + proxies the video. You run it on **any
machine/phone with internet**, then point StreamFix at it.

```bash
cd server
node proxy.js          # needs Node 18+
# opens http://localhost:8080
```

- On your **own computer**: open `http://localhost:8080`, search 4KHDhub, play.
- From your **phone** on the same Wi‑Fi: find the computer’s IP (`ipconfig` / `ifconfig`),
  then in StreamFix ⚙ **Settings → Proxy base URL** type `http://<COMPUTER_IP>:8080`
  (leave empty if you opened the app through the server itself). Now 4KHDhub search + playback
  work directly in the app.

The server also acts as the proxy that fixes CORS/Cloudflare/range for hubcloud-style links,
which is the real cure for the `2004` error.

---

## Why this fixes the errors

| Symptom | Cause | StreamFix fix |
|---|---|---|
| `bad HTTP 2004` | Host returns 403 (missing Referer / expired / Cloudflare) | Injects `Referer`/`UA` on HLS; proxies MP4 through server; auto-retry via proxy |
| Buffering on good Wi‑Fi | Weak buffering config / abrupt quality drops | Configurable buffering presets + stable ABR estimate |
| Link works then dies | Time-limited host link | “Open in external player” + re-resolve through proxy |

## Project layout
```
app/        the PWA (index.html, css, js, vendored hls.js, manifest, service worker)
server/     optional Node proxy + 4KHDhub scraper (zero deps)
```
The `app` works fully on its own (demo + paste-link + external player). The `server` unlocks
in-app 4KHDhub browsing and the most reliable playback of protected hosts.

---

## Building / serving locally for development
```bash
# any static server works, e.g.:
npx serve app
# or use the included proxy server which also serves the app:
cd server && node proxy.js
```
