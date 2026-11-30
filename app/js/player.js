// =====================================================================
//  StreamFix robust video player
//  Goal: kill Cloudstream's "ERROR_CODE_IO_BAD_HTTP_STATUS(2004)"
//  and the buffering by:
//   1. Injecting Referer/Origin on HLS segment requests (many hosts 403
//      without a Referer -> that 403 is exactly what becomes 2004).
//   2. Routing through an optional proxy when headers/cookies/CORS are
//      required (covers MP4 hosts that ignore browser header injection).
//   3. Smart, configurable buffering so strong-internet users stop stalling.
//   4. Automatic recovery + an "Open in external player" escape hatch.
// =====================================================================
import { store } from './store.js';

const Hls = window.Hls;

const BUFFER_PRESETS = {
  low:      { maxBufferLength: 12, maxMaxBufferLength: 30,  backBufferLength: 30, fragLoadingMaxRetry: 4, manifestLoadingMaxRetry: 4, levelLoadingMaxRetry: 4 },
  balanced: { maxBufferLength: 30, maxMaxBufferLength: 60,  backBufferLength: 60, fragLoadingMaxRetry: 6, manifestLoadingMaxRetry: 6, levelLoadingMaxRetry: 6 },
  high:     { maxBufferLength: 60, maxMaxBufferLength: 120, backBufferLength: 90, fragLoadingMaxRetry: 8, manifestLoadingMaxRetry: 8, levelLoadingMaxRetry: 8 },
};

export class Player {
  constructor() {
    this.video = document.getElementById('video');
    this.stage = document.getElementById('player-stage');
    this.hls = null;
    this.mediaId = null;
    this.current = null;        // {url, title, headers}
    this.triedProxy = false;
    this.locked = false;
    this._bind();
  }

  /* ---------------- public API ---------------- */
  async load({ url, title, headers = {}, mediaId = null, subtitles = [] }) {
    this.mediaId = mediaId;
    this._lastNativeUrl = url;   // keep original for re-proxy on native error
    this._setTitle(title || '');
    this._showBuffering(true);
    this._destroyHls();

    let playUrl = url;
    const needsHeaders = Object.keys(headers).length > 0;
    const configured = (store.get('proxy') || '').trim().replace(/\/+$/, '');
    // Use configured proxy, else same-origin proxy when served by our Node server.
    const proxy = configured || (window.__SF_HAS_PROXY__ ? location.origin : '');

    // Decide whether to route through the proxy.
    // Proxy is used when: a proxy is configured AND (headers are required OR it's
    // a direct file that the user opted to proxy). This fixes CORS + cookie hosts.
    if (proxy && (needsHeaders || this._forceProxy)) {
      playUrl = this._proxyUrl(proxy, url, headers);
      headers = {}; // proxy applies them server-side
    }

    this.current = { url: playUrl, title, headers };
    this._resume = mediaId ? store.getResume(mediaId) : null;

    const isHls = /\.m3u8(\?|$)/i.test(playUrl);
    const isDash = /\.mpd(\?|$)/i.test(playUrl);

    try {
      if (isHls && Hls && Hls.isSupported()) {
        this._loadHls(playUrl, headers, proxy, needsHeaders);
      } else if (isHls && this.video.canPlayType('application/vnd.apple.mpegurl')) {
        // Native HLS (Safari/iOS) — not subject to CORS, uses device engine.
        this.video.src = playUrl;
        this._attachNative();
      } else if (isDash && this.video.canPlayType('application/dash+xml')) {
        this.video.src = playUrl;
        this._attachNative();
      } else {
        // MP4 / direct — native element. Headers can't be set here, so if they
        // are required and no proxy was used, fall back to proxy now.
        if (needsHeaders && proxy && !this._forceProxy) {
          this._forceProxy = true;
          return this.load({ url, title, headers, mediaId, subtitles });
        }
        this.video.src = playUrl;
        this._attachNative();
      }
      if (subtitles && subtitles.length) this._addSubtitles(subtitles);
      this._applySpeed(store.get('speed') || 1);
      await this._tryPlay();
    } catch (e) {
      this._fail(e);
    }
  }

  destroy() {
    this._destroyHls();
    try { this.video.pause(); this.video.removeAttribute('src'); this.video.load(); } catch {}
    this._clearTimers();
  }

  /* ---------------- HLS ---------------- */
  _loadHls(url, headers, proxy, needsHeaders) {
    const preset = BUFFER_PRESETS[store.get('buffer')] || BUFFER_PRESETS.balanced;
    const referer = headers.Referer || headers.referer || this._deriveReferer(url);
    const origin = headers.Origin || headers.origin || (referer ? new URL(referer).origin : location.origin);

    const config = {
      ...preset,
      enableWorker: true,
      lowLatencyMode: false,
      startLevel: -1,                 // auto quality
      abrEwmaDefaultEstimate: 800000,  // assume decent bandwidth to avoid early downswitch
      xhrSetup: (xhr, u) => {
        if (referer) xhr.setRequestHeader('Referer', referer);
        xhr.setRequestHeader('Origin', origin);
        xhr.setRequestHeader('Accept', '*/*');
        // Copy any caller-supplied headers (best-effort; UA is ignored by browsers).
        for (const [k, v] of Object.entries(headers)) {
          if (/^(referer|origin|accept)$/i.test(k)) continue;
          try { xhr.setRequestHeader(k, v); } catch {}
        }
      },
    };

    const hls = new Hls(config);
    this.hls = hls;
    hls.loadSource(url);
    hls.attachMedia(this.video);

    hls.on(Hls.Events.MANIFEST_PARSED, () => { this._buildQualityMenu(hls); this._tryPlay(); });
    hls.on(Hls.Events.LEVEL_LOADED, () => this._showBuffering(false));
    hls.on(Hls.Events.FRAG_BUFFERED, () => this._showBuffering(false));
    hls.on(Hls.Events.ERROR, (evt, data) => this._onHlsError(hls, data, url, headers, proxy, needsHeaders));
    this.video.addEventListener('waiting', () => this._showBuffering(true));
    this.video.addEventListener('playing', () => this._showBuffering(false));
  }

  _onHlsError(hls, data, url, headers, proxy, needsHeaders) {
    if (!data.fatal) {
      // Non-fatal (e.g. a single segment 404) — let hls.js retry via its config.
      this._showBuffering(false);
      return;
    }
    if (data.type === Hls.ErrorTypes.NETWORK_ERROR) {
      // Likely a 403/Cloudflare on a segment. If we haven't tried the proxy yet, do.
      if (proxy && !this.triedProxy) {
        this.triedProxy = true;
        this._toast('Retrying through proxy…');
        this._forceProxy = true;
        this.load({ url, title: this.current?.title, headers, mediaId: this.mediaId });
        return;
      }
      this._toast('Network error — try “Open in external player”');
      hls.startLoad();
    } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
      hls.recoverMediaError();
    } else {
      this._fail(new Error('Playback error (host blocked or link expired)'));
    }
  }

  /* ---------------- native (MP4 / iOS HLS / DASH) ---------------- */
  _attachNative() {
    this.video.addEventListener('waiting', () => this._showBuffering(true));
    this.video.addEventListener('playing', () => this._showBuffering(false));
    this.video.addEventListener('canplay', () => this._showBuffering(false));
    this.video.addEventListener('error', () => {
      // HTML5 media error — usually a bad HTTP status on the file (the 2004 cousin).
      if (!this.triedProxy && (store.get('proxy') || '').trim()) {
        this.triedProxy = true; this._forceProxy = true;
        if (this._lastNativeUrl) this.load({ url: this._lastNativeUrl, title: this.current?.title, mediaId: this.mediaId });
      } else {
        this._fail(new Error('This host blocked the file or the link expired. Use “Open in external player”.'));
      }
    });
  }

  /* ---------------- helpers ---------------- */
  _deriveReferer(url) {
    try { return new URL(url).origin + '/'; } catch { return ''; }
  }
  _proxyUrl(proxy, url, headers) {
    const u = new URL(proxy.replace(/\/?$/, '') + '/proxy');
    u.searchParams.set('url', url);
    if (headers.Referer) u.searchParams.set('ref', headers.Referer);
    if (headers['User-Agent']) u.searchParams.set('ua', headers['User-Agent']);
    return u.toString();
  }
  async _tryPlay() {
    try {
      await this.video.play();
      this._showBuffering(false);
      if (this._resume && this._resume.t > 5 && this._resume.t < (this._resume.d - 5)) {
        const ok = confirm(`Resume from ${this._fmt(this._resume.t)}?`);
        if (ok) this.video.currentTime = this._resume.t;
      }
    } catch (e) {
      // Autoplay may be blocked; show a tap-to-play overlay.
      this._showBuffering(false);
      this._toast('Tap the screen to play');
    }
  }
  _applySpeed(s) { this.video.playbackRate = parseFloat(s) || 1; document.getElementById('p-speed').textContent = (parseFloat(s) || 1) + '×'; }
  _buildQualityMenu(hls) {
    const btn = document.getElementById('p-quality');
    const levels = hls.levels || [];
    if (!levels.length) { btn.textContent = 'Auto'; return; }
    btn.onclick = () => {
      const items = ['Auto', ...levels.map((l, i) => (l.height ? l.height + 'p' : Math.round(l.bitrate/1000) + 'k'))];
      const pick = prompt('Quality:\n' + items.map((x,i)=>`${i}: ${x}`).join('\n'), '0');
      if (pick === null) return;
      const idx = parseInt(pick, 10);
      hls.currentLevel = isNaN(idx) ? -1 : idx - 1;
      btn.textContent = items[idx] || 'Auto';
    };
    btn.textContent = 'Auto';
  }
  _addSubtitles(subs) {
    subs.forEach((s, i) => {
      const tr = document.createElement('track');
      tr.kind = 'subtitles'; tr.src = s.url; tr.label = s.lang || ('sub' + i); tr.default = i === 0;
      this.video.appendChild(tr);
    });
  }

  _fail(err) {
    this._showBuffering(false);
    console.error(err);
    this._toast('Playback failed: ' + (err?.message || err));
    document.getElementById('p-external').classList.add('pulse');
  }

  /* ---------------- UI / gestures (bound once) ---------------- */
  _bind() {
    const v = this.video;
    document.getElementById('p-play').onclick = () => this._togglePlay();
    document.getElementById('p-back').onclick = () => window.dispatchEvent(new CustomEvent('player:close'));
    document.getElementById('p-full').onclick = () => this._toggleFull();
    document.getElementById('p-speed').onclick = () => this._cycleSpeed();
    document.getElementById('p-external').onclick = () => this._openExternal();
    document.getElementById('p-lock').onclick = () => this._toggleLock();

    v.addEventListener('timeupdate', () => this._onTime());
    v.addEventListener('durationchange', () => this._onTime());
    v.addEventListener('progress', () => this._onProgress());
    v.addEventListener('ended', () => this._toast('Ended'));

    this._bindGestures();
  }

  _togglePlay() {
    const v = this.video;
    if (v.paused) v.play(); else v.pause();
    document.getElementById('p-play').textContent = v.paused ? '▶' : '❚❚';
  }
  _cycleSpeed() {
    const speeds = [0.25, 0.5, 0.75, 1, 1.25, 1.5, 1.75, 2];
    let i = speeds.indexOf(parseFloat(this.video.playbackRate) || 1);
    i = (i + 1) % speeds.length;
    this._applySpeed(speeds[i]); store.set('speed', speeds[i]);
  }
  _toggleFull() {
    const el = this.stage;
    if (!document.fullscreenElement) el.requestFullscreen?.(); else document.exitFullscreen?.();
  }
  _toggleLock() {
    this.locked = !this.locked;
    this.stage.classList.toggle('locked', this.locked);
    document.getElementById('p-lock').textContent = this.locked ? '🔓' : '🔒';
  }
  _openExternal() {
    const url = this.current?.url || '';
    const isAndroid = /android/i.test(navigator.userAgent);
    navigator.clipboard?.writeText(url).then(() => this._toast('Link copied'));
    if (isAndroid) {
      const intent = `intent://${url.replace(/^https?:\/\//,'')}#Intent;type=video/*;package=org.videolan.vlc;S.title=${encodeURIComponent(this.current?.title||'Video')};end`;
      try { location.href = intent; } catch {}
      setTimeout(() => this._toast('Opened VLC. If nothing happened, paste the copied link into VLC/MX Player.'), 600);
    } else {
      this._toast('Link copied — paste it into VLC / MX Player / OutPlayer.');
    }
  }

  _onTime() {
    const v = this.video;
    const cur = v.currentTime || 0, dur = v.duration || 0;
    document.getElementById('p-time').textContent = `${this._fmt(cur)} / ${this._fmt(dur)}`;
    const pct = dur ? (cur / dur) * 100 : 0;
    document.getElementById('seek-played').style.width = pct + '%';
    document.getElementById('seek-handle').style.left = pct + '%';
    if (this.mediaId && cur > 3 && dur > 10) store.setResume(this.mediaId, cur, dur);
  }
  _onProgress() {
    const v = this.video;
    if (v.buffered.length && v.duration) {
      const end = v.buffered.end(v.buffered.length - 1);
      document.getElementById('seek-buffered').style.width = (end / v.duration * 100) + '%';
    }
  }
  _fmt(s) {
    s = Math.max(0, Math.floor(s || 0));
    const h = Math.floor(s/3600), m = Math.floor((s%3600)/60), sec = s%60;
    return (h? h+':' : '') + String(m).padStart(h?2:1,'0') + ':' + String(sec).padStart(2,'0');
  }

  _bindGestures() {
    const stage = this.stage, v = this.video;
    let hideT = null;
    const show = () => {
      stage.querySelectorAll('.player-ui').forEach(e => e.classList.remove('hidden'));
      clearTimeout(hideT);
      hideT = setTimeout(() => { if (!v.paused && !this.locked) stage.querySelectorAll('.player-ui').forEach(e=>e.classList.add('hidden')); }, 3500);
    };
    this._clearTimers = () => clearTimeout(hideT);
    stage.addEventListener('pointerdown', show);

    // seekbar drag
    const bar = document.getElementById('seekbar');
    let seeking = false;
    const seekTo = (clientX) => {
      const r = bar.getBoundingClientRect();
      const pct = Math.min(1, Math.max(0, (clientX - r.left) / r.width));
      if (v.duration) { v.currentTime = pct * v.duration; document.getElementById('seek-played').style.width = (pct*100)+'%'; }
    };
    bar.addEventListener('pointerdown', e => { seeking = true; bar.setPointerCapture(e.pointerId); seekTo(e.clientX); });
    bar.addEventListener('pointermove', e => { if (seeking) seekTo(e.clientX); });
    bar.addEventListener('pointerup', () => seeking = false);

    // double-tap seek
    let lastTap = 0;
    stage.addEventListener('dblclick', e => {
      const x = e.clientX, w = innerWidth;
      v.currentTime += (x > w/2 ? 10 : -10);
      this._gestureText((x > w/2 ? '⏩ +10s' : '⏪ -10s'));
    });

    // swipe: vertical = brightness/volume, horizontal (when paused or on video) = seek
    let sx=0, sy=0, mode=null, vol0=0, startT=0;
    stage.addEventListener('touchstart', e => {
      if (e.touches.length !== 1) return;
      sx = e.touches[0].clientX; sy = e.touches[0].clientY;
      vol0 = v.volume; startT = v.currentTime;
    }, {passive:true});
    stage.addEventListener('touchmove', e => {
      if (e.touches.length !== 1 || this.locked) return;
      const dx = e.touches[0].clientX - sx, dy = e.touches[0].clientY - sy;
      if (!mode) mode = Math.abs(dx) > Math.abs(dy) ? 'seek' : 'vol';
      if (mode === 'vol') {
        const nv = Math.min(1, Math.max(0, vol0 - dy/200));
        v.volume = nv; this._indicator('🔊 ' + Math.round(nv*100) + '%');
      } else if (mode === 'seek') {
        if (v.duration) { v.currentTime = Math.min(v.duration, Math.max(0, startT + dx*0.5)); this._gestureText(this._fmt(v.currentTime)); }
      }
    }, {passive:true});
    stage.addEventListener('touchend', () => { setTimeout(()=>mode=null, 50); });
  }

  _gestureText(t) {
    const el = document.getElementById('center-gesture');
    el.textContent = t; el.classList.add('show');
    clearTimeout(this._gt); this._gt = setTimeout(()=>el.classList.remove('show'), 500);
  }
  _indicator(t) {
    const el = document.getElementById('indicator');
    el.textContent = t; el.classList.add('show');
    clearTimeout(this._it); this._it = setTimeout(()=>el.classList.remove('show'), 700);
  }
  _showBuffering(on) { document.getElementById('buffering').classList.toggle('on', !!on); }
  _setTitle(t) { document.getElementById('p-title').textContent = t; }
  _toast(m) {
    const el = document.getElementById('toast');
    el.textContent = m; el.hidden = false;
    clearTimeout(this._tt); this._tt = setTimeout(()=>el.hidden = true, 2600);
  }
  _destroyHls() { if (this.hls) { try { this.hls.destroy(); } catch {} this.hls = null; } }
}
