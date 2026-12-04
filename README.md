# 4K: your own private debrid

4K is a torrent streaming server that only you use. You paste a magnet link on your phone. A free cloud server downloads the torrent at datacenter speed and streams it back to you over HTTPS, the same way Real-Debrid and similar services work, except this one belongs to you and costs nothing.

- **Playback starts within seconds.** You don't wait for the whole download. When you jump ahead in the video, the server fetches that part first.
- **It works on any phone.** Use the built-in player, or tap **VLC**, **MX Player**, **Just Player** (Android) or **VLC**, **Infuse**, **Outplayer** (iPhone).
- **Debrid mode** downloads the whole torrent to your server, so you can stream it or save it to your phone later at full speed.
- **Compatibility mode** handles MKV, HEVC, AC3 and DTS files that phone browsers can't play. The server converts them on the fly.
- **Subtitles:** the player loads `.srt` and `.vtt` files from the torrent automatically.
- **Playlist links** let you watch a whole season in VLC.
- **App mode:** add 4K to your home screen. On Android you can then tap any magnet link, or share one to 4K, and it opens there.
- **No maintenance:** unused torrents delete themselves after 48 hours, the disk can't fill up, and the app updates itself every week.
- **Privacy:** a password protects everything. Every file link is signed, so a shared link opens only that one file.

---

## Setup (about 15 minutes, all on your phone, no coding)

The server runs on **Oracle Cloud's "Always Free" plan**. It's free for good (not a trial) and includes 10 TB of traffic a month (hundreds of movies), 2 CPU cores, 12 GB of RAM and up to 200 GB of disk.

> **Why Oracle?** It's the only free host I found that has enough bandwidth for video and allows running a torrent server.
> - **Render** gives only 5 GB of traffic a month and sleeps when idle.
> - **Hugging Face** blocks torrent ports, and its Docker Spaces need a paid plan.
> - **GitHub Codespaces/Actions** and **Google Colab** forbid this kind of use in their terms, so you could lose your account.

### Step 1: Create a free Oracle Cloud account
1. Open **https://signup.cloud.oracle.com** in your phone browser. You may want to turn on "Desktop site" in the browser menu.
2. Enter your email, name and country.
3. **Home Region:** pick one near you, for example **Singapore**, **Japan East (Tokyo)** or **Japan Central (Osaka)**. You can't change it later.
4. Oracle asks for a **card to verify that you're a real person**. A credit card or a Visa/Mastercard debit card works. The free plan never charges it, though your bank may briefly show a small hold that Oracle releases. Some prepaid or virtual cards get rejected. If that happens, try a different card.
5. Wait for the "Your account is ready" email, then sign in.

### Step 2: Create the server
1. In the Oracle Cloud console, tap **☰ Menu → Compute → Instances → Create instance**.
2. **Name:** type `4k`.
3. **Image and shape → Edit:**
   - **Image:** tap *Change image*, choose **Ubuntu**, then **Canonical Ubuntu 24.04**.
   - **Shape:** tap *Change shape*, choose **Ampere**, then **VM.Standard.A1.Flex**. Set **2 OCPUs** and **12 GB memory**.
     *If you get "Out of capacity", choose **Specialty and previous generation**, then **VM.Standard.E2.1.Micro** instead. It's also free and works fine, just slower at compatibility mode.*
4. **Networking:** leave the defaults. Make sure **"Assign a public IPv4 address" is ON**.
5. **SSH keys:** choose **"No SSH keys"**. You don't need them.
6. **Boot volume** (optional but recommended): turn on *Specify a custom boot volume size* and enter **150** GB. That's still free.
7. Tap **Show advanced options**, then the **Management** tab, then **Paste cloud-init script**. Paste the 3 lines below, **replacing `PUT-YOUR-PASSWORD-HERE` with your own password** (use only letters and numbers):

   ```bash
   #!/bin/bash
   export FOURK_PASSWORD='PUT-YOUR-PASSWORD-HERE'
   curl -fsSL https://raw.githubusercontent.com/anpark101/4k/main/deploy/install.sh | bash
   ```

8. Tap **Create**. Wait until the status turns green and says **RUNNING**, then **copy the "Public IP address"** (it looks like `140.238.12.34`).

### Step 3: Open the firewall (one rule)
1. On the instance page, under *Primary VNIC*, tap the **Subnet** link.
2. Open the **Security** tab (older consoles call it *Security Lists*) and tap **Default Security List…**.
3. Tap **Add Ingress Rules** and fill in:
   - **Source CIDR:** `0.0.0.0/0`
   - **IP Protocol:** **All Protocols**
4. Tap **Add Ingress Rules**.

*(The server runs its own firewall on top of this rule and only allows web traffic and torrent traffic.)*

### Step 4: Open your debrid 🎉
Wait **5–10 minutes** while the server installs itself. Then open this address on your phone, putting your IP in it **with dashes instead of dots**:

```
https://140-238-12-34.sslip.io
```

Log in with your password and bookmark the page. In the ⋮ menu, tap **Install 4K as an app** and **Open magnet links with 4K**.

---

## Using it
| You want to… | Do this |
|---|---|
| Watch something now | Paste a magnet and tap **▶ Stream now**. The biggest video starts playing automatically. |
| Download everything to the server first | Tick **"Also download everything…"** before adding, or tap **☁ Download all** on a torrent. |
| Use VLC or MX Player | Tap **VLC** or **MX Player** in the player. If the app isn't installed, the Play Store opens. |
| Watch a whole season | Tap **📃 Playlist link** and open it in VLC. |
| Save a file to your phone | Tap **⬇ Download**. Your phone downloads from your server at full speed. |
| No picture or no sound in the browser | Tap **🛠 Compatibility mode**, or use VLC, which plays every format. |
| Change your password | Go to **⋮ → Change password**. |

**Is it slow to start?** Speed depends on how many people share (seed) the torrent. Popular torrents start in 2–5 seconds. Torrents with 0–2 seeders may not work at all, which is true on every debrid.

## Troubleshooting
- **The page doesn't open after 15 minutes:** check that you added the firewall rule (Step 3) and used *dashes* in the address. If `https://` doesn't work yet, wait a few more minutes, because the free HTTPS certificate is still being issued.
- **I forgot my password:** in Oracle Cloud, open the instance, tap **Terminate** (also delete the boot volume), and do Step 2 again with a new password. It takes 10 minutes.
- **I want to restart the server:** open the instance in Oracle Cloud and tap **Reboot**. Your torrents are restored automatically.

## Please be responsible
4K is a tool, like a torrent app. Only stream or download content you have the right to access, such as public-domain films, Creative Commons media, Linux ISOs, or your own uploads. Copyright laws differ by country, and you're responsible for how you use it.

---

### For techies
- Node.js 22 + [WebTorrent](https://webtorrent.io) + Express. There's no database: state lives in `DATA_DIR/state.json`, with `.torrent` metadata cached in `DATA_DIR/torrents/`.
- The installer (`deploy/install.sh`) works on Ubuntu, Debian and Oracle Linux, on x64 and arm64. It installs Node 22, ffmpeg and Caddy (automatic HTTPS on `<ip>.sslip.io`), sets up systemd units `4k` and `caddy-4k`, adds firewall rules, adds swap on small servers, and schedules a weekly self-update (`/usr/local/bin/4k-update`).
- Config lives in `/etc/4k.env`:

  | Variable | Default | Meaning |
  |---|---|---|
  | `PASSWORD` | (required) | Login password. A password changed in the UI is stored in `DATA_DIR/password` and takes priority. |
  | `PORT` / `HOST` | `8080` / `0.0.0.0` | Web server address. The installer sets `127.0.0.1` behind Caddy. |
  | `DATA_DIR` | `./data` | Where downloads and state are stored. |
  | `TORRENT_PORT` | `6881` | BitTorrent TCP/uTP port. DHT uses this port + 1. |
  | `KEEP_HOURS` | `48` | Torrents that nobody has played for this long get deleted. `0` turns this off. |
  | `MIN_FREE_GB` | `3` | Least-recently-used torrents get deleted to keep this much disk free. |
  | `UPLOAD_LIMIT_KB` | `0` | Upload speed cap in KB/s. `0` means unlimited. |

- `Dockerfile` is included for any host that runs containers. Expose 8080 and 6881 TCP/UDP, mount `/data`, and set `PASSWORD`.
- WebRTC peers are deliberately turned off (`stubs/webrtc-polyfill`). They don't help a server, and leaving them out removes a heavy native dependency.
- API: `POST /api/login`, `GET/POST /api/torrents`, `DELETE /api/torrents/:hash`, `POST /api/torrents/:hash/full`, `POST /api/torrents/:hash/files/:idx/pick`, `GET /api/probe/:hash/:idx`. Streams: `/f/:hash/:idx/:sig/:name` (supports byte ranges), `/tc/…/video.mp4?start=` (ffmpeg fMP4), `/sub/…/sub.vtt`, `/m3u/:hash/:sig/x.m3u`.
