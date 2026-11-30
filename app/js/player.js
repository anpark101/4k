// =====================================================================
//  StreamFix robust player  —  fixes Cloudstream's bad HTTP 2004 + buffering
//  and replicates Cloudstream's player display (custom subtitle engine,
//  gestures, skip, resize, lock, quality, speed).
// =====================================================================
import { store } from './store.js';
const Hls = window.Hls;
/** Base URL of the proxy built into the Android app (empty in a normal browser). */
export function nativeProxyBase(){ try { return (window.StreamFixNative && window.StreamFixNative.proxyBase()) || ''; } catch { return ''; } }

const BUFFER_PRESETS = {
  low:      { maxBufferLength: 12, maxMaxBufferLength: 30,  backBufferLength: 30, fragLoadingMaxRetry: 4, manifestLoadingMaxRetry: 4, levelLoadingMaxRetry: 4 },
  balanced: { maxBufferLength: 30, maxMaxBufferLength: 60,  backBufferLength: 60, fragLoadingMaxRetry: 6, manifestLoadingMaxRetry: 6, levelLoadingMaxRetry: 6 },
  high:     { maxBufferLength: 60, maxMaxBufferLength: 120, backBufferLength: 90, fragLoadingMaxRetry: 8, manifestLoadingMaxRetry: 8, levelLoadingMaxRetry: 8 },
};

export class Player {
  constructor() {
    this.video = document.getElementById('video');
    this.stage = document.getElementById('player-stage');
    this.overlay = document.getElementById('subtitle-overlay');
    this.hls = null;
    this.mediaId = null;
    this.current = null;
    this.triedProxy = false;
    this._forceProxy = false;
    this.locked = false;
    this.cues = [];          // active subtitle cues
    this.subOffset = 0;
    this._bind();
    this.applySubStyle();
  }

  /* ---------------- main load ---------------- */
  // mirrors: [{url,name,headers,type}] — backups handed over by Cloudstream.
  // When one fails (403 / 2004 / dead host) we automatically move to the next.
  async load({ url, title, headers = {}, mediaId = null, subtitles = [], mirrors = null, position = 0, type = '' }) {
    if (mirrors && mirrors.length) { this.mirrors = mirrors; this.mirrorIdx = Math.max(0, mirrors.findIndex(m => m.url === url)); }
    else if (!this._keepMirrors) { this.mirrors = [{ url, name: 'Main', headers, type }]; this.mirrorIdx = 0; }
    this._keepMirrors = false;
    if (subtitles && subtitles.length) this.subList = subtitles;
    else if (!this.subList) this.subList = [];
    this.mediaId = mediaId;
    this._lastNativeUrl = url;
    this._origHeaders = headers;
    this._startAt = position > 0 ? position : 0;
    this._setTitle(title || '');
    this._showBuffering(true);
    this._destroyHls();
    this.clearSubtitles(true);
    this._failed = false;

    const needsHeaders = Object.keys(headers).length > 0;
    const nativeProxy = nativeProxyBase();
    const configured = (store.get('proxy') || '').trim().replace(/\/+$/, '');
    const proxy = nativeProxy || configured || (window.__SF_HAS_PROXY__ ? location.origin : '');
    let playUrl = url;
    // Inside the Android app every request goes through the built-in proxy: it is the
    // only way to send Referer/User-Agent/Cookie and to get past CORS.
    if (proxy && (nativeProxy || needsHeaders || this._forceProxy)) {
      playUrl = this._proxyUrl(proxy, url, headers);
      headers = {};
    }
    this.current = { url: playUrl, origUrl: url, title, headers: this._origHeaders };
    this._resume = mediaId ? store.getResume(mediaId) : null;

    const isHls = /m3u8/i.test(type) || /\.m3u8(\?|$|#)/i.test(url) || /\.m3u8(\?|$)/i.test(playUrl);
    const isDash = /dash/i.test(type) || /\.mpd(\?|$)/i.test(url);
    try {
      if (isHls && Hls && Hls.isSupported()) this._loadHls(playUrl, headers, proxy, needsHeaders, url);
      else if (isHls && this.video.canPlayType('application/vnd.apple.mpegurl')) { this.video.src = playUrl; this._attachNative(); }
      else if (isDash && this.video.canPlayType('application/dash+xml')) { this.video.src = playUrl; this._attachNative(); }
      else {
        if (needsHeaders && proxy && !this._forceProxy && !nativeProxy) { this._forceProxy = true; this._keepMirrors = true; return this.load({ url, title, headers, mediaId, position, type }); }
        this.video.src = playUrl; this._attachNative();
      }
      this._autoSubtitle();
      this._applySpeed(store.get('speed') || 1);
      await this._tryPlay();
    } catch (e) { this._fail(e); }
  }

  /** Try the next backup mirror. Returns false when none are left. */
  nextMirror(reason) {
    if (!this.mirrors || this.mirrorIdx + 1 >= this.mirrors.length) return false;
    const t = this.video.currentTime || 0;
    this.mirrorIdx++;
    const m = this.mirrors[this.mirrorIdx];
    this._toast(`${reason || 'Source failed'} — switching to ${m.name || 'source ' + (this.mirrorIdx + 1)}`);
    this.playMirror(this.mirrorIdx, t);
    return true;
  }
  playMirror(i, at) {
    const m = this.mirrors[i]; if (!m) return;
    this.mirrorIdx = i; this._keepMirrors = true; this.triedProxy = false;
    const t = at != null ? at : (this.video.currentTime || 0);
    this.load({ url: m.url, title: this.current?.title, headers: m.headers || {}, mediaId: this.mediaId, position: t > 3 ? t : this._startAt, type: m.type || '' });
  }

  /* ---------------- HLS ---------------- */
  _loadHls(url, headers, proxy, needsHeaders, origUrl) {
    const preset = BUFFER_PRESETS[store.get('buffer')] || BUFFER_PRESETS.balanced;
    const referer = headers.Referer || headers.referer || this._deriveReferer(url);
    const origin = headers.Origin || headers.origin || (referer ? new URL(referer).origin : location.origin);
    const hls = new Hls({
      ...preset, enableWorker: true, lowLatencyMode: false, startLevel: -1,
      abrEwmaDefaultEstimate: 800000,
      xhrSetup: (xhr, u) => {
        if (referer) xhr.setRequestHeader('Referer', referer);
        xhr.setRequestHeader('Origin', origin);
        xhr.setRequestHeader('Accept', '*/*');
        for (const [k, v] of Object.entries(headers)) {
          if (/^(referer|origin|accept)$/i.test(k)) continue;
          try { xhr.setRequestHeader(k, v); } catch {}
        }
      },
    });
    this.hls = hls;
    hls.loadSource(url); hls.attachMedia(this.video);
    hls.on(Hls.Events.MANIFEST_PARSED, () => { this._buildQualityMenu(hls); this._tryPlay(); });
    hls.on(Hls.Events.LEVEL_LOADED, () => this._showBuffering(false));
    hls.on(Hls.Events.FRAG_BUFFERED, () => this._showBuffering(false));
    hls.on(Hls.Events.ERROR, (e, d) => this._onHlsError(hls, d, origUrl, headers, proxy, needsHeaders));
    if (!this._hlsBound) {
      this._hlsBound = true;
      this.video.addEventListener('waiting', () => this._showBuffering(true));
      this.video.addEventListener('playing', () => this._showBuffering(false));
    }
  }

  _onHlsError(hls, data, url, headers, proxy, needsHeaders) {
    if (!data.fatal) { this._showBuffering(false); return; }
    if (data.type === Hls.ErrorTypes.NETWORK_ERROR) {
      const code = data.response && data.response.code;
      if ((data.details === 'manifestLoadError' || code >= 400 || this._netFails > 2) && this.nextMirror(code ? 'HTTP ' + code : 'Network error')) return;
      this._netFails = (this._netFails || 0) + 1;
      if (proxy && !this.triedProxy && !nativeProxyBase()) {
        this.triedProxy = true; this._toast('Retrying through proxy…');
        this._forceProxy = true; this.load({ url, title: this.current?.title, headers, mediaId: this.mediaId });
        return;
      }
      this._toast('Network hiccup — retrying…'); setTimeout(() => hls.startLoad(), 800);
    } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
      this._mediaFails = (this._mediaFails || 0) + 1;
      if (this._mediaFails > 2 && this.nextMirror('Cannot decode this source')) return;
      hls.recoverMediaError();
    }
    else if (!this.nextMirror('Source failed')) this._fail(new Error('Host blocked the file or the link expired'));
  }

  _attachNative() {
    if (this._nativeBound) return;
    this._nativeBound = true;
    this.video.addEventListener('waiting', () => this._showBuffering(true));
    this.video.addEventListener('playing', () => this._showBuffering(false));
    this.video.addEventListener('canplay', () => this._showBuffering(false));
    this.video.addEventListener('error', () => {
      if (this.hls || !this.video.getAttribute('src')) return; // hls.js handles its own errors
      const err = this.video.error;
      const why = err && err.code === 4 ? 'Format not supported' : 'Source failed';
      if (this.nextMirror(why)) return;
      if (!nativeProxyBase() && !this.triedProxy && (store.get('proxy') || '').trim()) {
        this.triedProxy = true; this._forceProxy = true; this._keepMirrors = true;
        if (this._lastNativeUrl) this.load({ url: this._lastNativeUrl, title: this.current?.title, headers: this._origHeaders || {}, mediaId: this.mediaId });
      } else this._fail(new Error(why === 'Format not supported' ? 'This file format/codec cannot play here. Try another source or “↗ external player”.' : 'This host blocked the file or the link expired. Try another source.'));
    });
  }

  /* ---------------- subtitles ---------------- */
  async setSubtitles(url, headers = {}, name = '') {
    try {
      const np = nativeProxyBase();
      const target = np && /^https?:/i.test(url) ? this._proxyUrl(np, url, headers || {}) : url;
      const r = await fetch(target, np ? {} : { headers: headers || {} });
      if (!r.ok) throw new Error('HTTP ' + r.status);
      const text = await r.text();
      this.cues = parseSubs(text);
      this.activeSub = url;
      if (!this.cues.length) throw new Error('empty');
      this._toast((name || 'Subtitles') + ' loaded');
    } catch (e) { this.activeSub = null; this._toast('Could not load subtitles'); }
  }
  _autoSubtitle() {
    const list = this.subList || [];
    if (!list.length) return;
    if (this.activeSub) { const cur = list.find(x => x.url === this.activeSub); if (cur) return this.setSubtitles(cur.url, cur.headers, cur.name); }
    if (store.get('subsOff')) return;
    const pref = (store.get('subLang') || 'en').toLowerCase();
    const pick = list.find(x => (x.lang || '').toLowerCase().startsWith(pref)) || list.find(x => /english/i.test(x.name || '')) || null;
    if (pick) this.setSubtitles(pick.url, pick.headers, pick.name);
  }
  clearSubtitles(keepChoice) { this.cues = []; if (!keepChoice) this.activeSub = null; this.overlay.innerHTML = ''; this.overlay.classList.add('hide'); }
  applySubStyle() {
    const s = store.sub();
    this.subOffset = s.offset || 0;
    const align = (s.align || 'bottom-center').split('-'); // [v,h]
    const v = align[0], h = align[1];
    this.overlay.style.bottom = v === 'bottom' ? s.elevation + '%' : '';
    this.overlay.style.top = v === 'top' ? s.elevation + '%' : '';
    this.overlay.style.justifyContent = v === 'top' ? 'flex-start' : v === 'mid' ? 'center' : 'flex-end';
    this.overlay.style.alignItems = h === 'left' ? 'flex-start' : h === 'right' ? 'flex-end' : 'center';
    if (this._lastCueText) this._render(this._lastCueText);
  }
  _render(text) {
    const s = store.sub();
    const edge = this._edgeCss(s);
    const bg = s.bg && s.bg !== '#00000000' ? `background:${s.bg};` : '';
    const win = s.window && s.window !== '#00000000' ? `background:${s.window};padding:.3em .6em;border-radius:8px;` : '';
    const weight = s.bold ? 'font-weight:700;' : '';
    const style2 = s.italic ? 'font-style:italic;' : '';
    const lines = text.split(/\n+/).map(t => `<span class="sub-line" style="${bg}${weight}${style2}">${esc(t)}</span>`).join('<br>');
    this.overlay.className = '';
    this.overlay.style.cssText = this.overlay.style.cssText; // keep position
    this.overlay.innerHTML =
      `<div class="sub-window" style="font-family:${s.font};font-size:${s.size}px;color:${s.text};${edge}${win}">${lines}</div>`;
    this.overlay.classList.remove('hide');
  }
  _edgeCss(s) {
    const o = s.outline || '#000';
    switch (s.edge) {
      case 'outline': return `-webkit-text-stroke:2px ${o};paint-order:stroke fill;text-shadow:0 0 1px ${o};`;
      case 'shadow': return `text-shadow:0 2px 2px ${o};`;
      case 'raised': return `text-shadow:-1px -1px 0 ${o}, 1px 1px 0 rgba(255,255,255,.25);`;
      case 'depressed': return `text-shadow:1px 1px 0 ${o}, -1px -1px 0 rgba(255,255,255,.25);`;
      default: return '';
    }
  }
  _updateSubs() {
    if (!this.cues.length) return;
    const t = this.video.currentTime - (this.subOffset || 0) / 1000;
    const cue = this.cues.find(c => t >= c.start && t <= c.end);
    const txt = cue ? cue.text : '';
    if (txt !== this._lastCueText) {
      this._lastCueText = txt;
      if (txt) this._render(txt); else { this.overlay.innerHTML = ''; this.overlay.classList.add('hide'); }
    }
  }

  /* ---------------- helpers ---------------- */
  _deriveReferer(url){ try { return new URL(url).origin + '/'; } catch { return ''; } }
  _proxyUrl(proxy, url, headers){
    const u = new URL(proxy.replace(/\/?$/, '') + '/proxy');
    u.searchParams.set('url', url);
    if (headers.Referer) u.searchParams.set('ref', headers.Referer);
    if (headers['User-Agent']) u.searchParams.set('ua', headers['User-Agent']);
    if (headers && Object.keys(headers).length) u.searchParams.set('h', JSON.stringify(headers));
    return u.toString();
  }
  async _tryPlay() {
    try {
      if (this._startAt > 3) { const t = this._startAt; this._startAt = 0; const go = () => { try { this.video.currentTime = t; } catch {} }; if (this.video.readyState >= 1) go(); else this.video.addEventListener('loadedmetadata', go, { once: true }); this._resume = null; }
      await this.video.play();
      this._showBuffering(false);
      this._netFails = 0; this._mediaFails = 0;
      if (this._resume && this._resume.t > 5 && this._resume.t < (this._resume.d - 5) && confirm(`Resume from ${this._fmt(this._resume.t)}?`))
        this.video.currentTime = this._resume.t;
    } catch { this._showBuffering(false); this._toast('Tap the screen to play'); }
  }
  _applySpeed(s){ this.video.playbackRate = parseFloat(s) || 1; document.getElementById('p-speed').textContent = (parseFloat(s)||1)+'×'; }
  _buildQualityMenu(hls){
    const btn = document.getElementById('p-quality');
    const levels = hls.levels || [];
    if (!levels.length){ btn.textContent='Auto'; return; }
    btn.onclick = () => {
      const items = ['Auto', ...levels.map((l,i)=> l.height? l.height+'p' : Math.round(l.bitrate/1000)+'k')];
      const pick = prompt('Quality:\n'+items.map((x,i)=>`${i}: ${x}`).join('\n'), '0');
      if (pick===null) return;
      const idx = parseInt(pick,10); hls.currentLevel = isNaN(idx)? -1 : idx-1;
      btn.textContent = items[idx] || 'Auto';
    };
    btn.textContent='Auto';
  }

  _fail(err){ this._showBuffering(false); console.error(err); this._toast('Playback failed: '+(err?.message||err)); document.getElementById('p-external').classList.add('pulse'); }
  destroy(){ this._destroyHls(); try{ this.video.pause(); this.video.removeAttribute('src'); this.video.load(); }catch{} this._clearTimers(); }

  /* ---------------- controls + gestures ---------------- */
  _bind(){
    const v=this.video;
    document.getElementById('p-play').onclick=()=>this._togglePlay();
    document.getElementById('p-back').onclick=()=>window.dispatchEvent(new CustomEvent('player:close'));
    document.getElementById('p-full').onclick=()=>this._toggleFull();
    document.getElementById('p-speed').onclick=()=>this._cycleSpeed();
    document.getElementById('p-external').onclick=()=>this._openExternal();
    document.getElementById('p-lock').onclick=()=>this._toggleLock();
    document.getElementById('p-resize').onclick=()=>this._cycleResize();
    document.getElementById('skip-btn').onclick=()=>{ v.currentTime += (this._skipTo||85); document.getElementById('skip-btn').hidden=true; };
    v.addEventListener('timeupdate', ()=>{ this._onTime(); this._updateSubs(); });
    v.addEventListener('durationchange', ()=>this._onTime());
    v.addEventListener('progress', ()=>this._onProgress());
    v.addEventListener('ended', ()=>this._toast('Ended'));
    this._bindGestures();
  }
  showSkip(label='Skip Intro', secs=85){ const b=document.getElementById('skip-btn'); b.textContent=label+' ≫'; this._skipTo=secs; b.hidden=false; }
  _togglePlay(){ const v=this.video; if(v.paused) v.play(); else v.pause(); document.getElementById('p-play').textContent=v.paused?'▶':'❚❚'; }
  _cycleSpeed(){ const sp=[0.25,0.5,0.75,1,1.25,1.5,1.75,2]; let i=sp.indexOf(parseFloat(this.video.playbackRate)||1); i=(i+1)%sp.length; this._applySpeed(sp[i]); store.set('speed',sp[i]); }
  _toggleFull(){ const el=this.stage; if(!document.fullscreenElement) el.requestFullscreen?.(); else document.exitFullscreen?.(); }
  _toggleLock(){ this.locked=!this.locked; this.stage.classList.toggle('locked',this.locked); document.getElementById('p-lock').textContent=this.locked?'🔓':'🔒'; }
  _cycleResize(){ const modes=['contain','cover','fill']; const cur=getComputedStyle(this.video).objectFit; let i=modes.indexOf(cur); i=(i+1)%modes.length; this.video.style.objectFit=modes[i]; this._toast('Resize: '+modes[i]); }

  _openExternal(){
    const url=this.current?.url||''; const isAndroid=/android/i.test(navigator.userAgent);
    navigator.clipboard?.writeText(url).then(()=>this._toast('Link copied'));
    if(isAndroid){ const intent=`intent://${url.replace(/^https?:\/\//,'')}#Intent;type=video/*;package=org.videolan.vlc;S.title=${encodeURIComponent(this.current?.title||'Video')};end`; try{location.href=intent;}catch{} setTimeout(()=>this._toast('Opened VLC. If nothing happened, paste the copied link into VLC/MX Player.'),600); }
    else this._toast('Link copied — paste it into VLC / MX Player / OutPlayer.');
  }

  _onTime(){ const v=this.video; const cur=v.currentTime||0,dur=v.duration||0; document.getElementById('p-time').textContent=`${this._fmt(cur)} / ${this._fmt(dur)}`; const pct=dur?(cur/dur)*100:0; document.getElementById('seek-played').style.width=pct+'%'; document.getElementById('seek-handle').style.left=pct+'%'; if(this.mediaId&&cur>3&&dur>10) store.setResume(this.mediaId,cur,dur); }
  _onProgress(){ const v=this.video; if(v.buffered.length&&v.duration){ const e=v.buffered.end(v.buffered.length-1); document.getElementById('seek-buffered').style.width=(e/v.duration*100)+'%'; } }
  _fmt(s){ s=Math.max(0,Math.floor(s||0)); const h=Math.floor(s/3600),m=Math.floor((s%3600)/60),sec=s%60; return (h?h+':':'')+String(m).padStart(h?2:1,'0')+':'+String(sec).padStart(2,'0'); }

  _bindGestures(){
    const stage=this.stage,v=this.video; let hideT=null;
    const show=()=>{ stage.querySelectorAll('.player-ui').forEach(e=>e.classList.remove('hidden')); clearTimeout(hideT); hideT=setTimeout(()=>{ if(!v.paused&&!this.locked) stage.querySelectorAll('.player-ui').forEach(e=>e.classList.add('hidden')); },3500); };
    this._clearTimers=()=>clearTimeout(hideT);
    stage.addEventListener('pointerdown',show);
    const bar=document.getElementById('seekbar'); let seeking=false;
    const seekTo=x=>{ const r=bar.getBoundingClientRect(); const pct=Math.min(1,Math.max(0,(x-r.left)/r.width)); if(v.duration){ v.currentTime=pct*v.duration; document.getElementById('seek-played').style.width=(pct*100)+'%'; } };
    bar.addEventListener('pointerdown',e=>{seeking=true;bar.setPointerCapture(e.pointerId);seekTo(e.clientX);});
    bar.addEventListener('pointermove',e=>{if(seeking)seekTo(e.clientX);});
    bar.addEventListener('pointerup',()=>seeking=false);
    stage.addEventListener('dblclick',e=>{ const x=e.clientX,w=innerWidth; v.currentTime+=(x>w/2?10:-10); this._gestureText(x>w/2?'⏩ +10s':'⏪ -10s'); });
    let sx=0,sy=0,mode=null,vol0=0,startT=0;
    stage.addEventListener('touchstart',e=>{ if(e.touches.length!==1)return; sx=e.touches[0].clientX;sy=e.touches[0].clientY;vol0=v.volume;startT=v.currentTime; },{passive:true});
    stage.addEventListener('touchmove',e=>{ if(e.touches.length!==1||this.locked)return; const dx=e.touches[0].clientX-sx,dy=e.touches[0].clientY-sy; if(!mode)mode=Math.abs(dx)>Math.abs(dy)?'seek':'vol'; if(mode==='vol'){ const nv=Math.min(1,Math.max(0,vol0-dy/200)); v.volume=nv; this._indicator('🔊 '+Math.round(nv*100)+'%'); } else if(mode==='seek'){ if(v.duration){ v.currentTime=Math.min(v.duration,Math.max(0,startT+dx*0.5)); this._gestureText(this._fmt(v.currentTime)); } } },{passive:true});
    stage.addEventListener('touchend',()=>setTimeout(()=>mode=null,50));
  }
  _gestureText(t){ const el=document.getElementById('center-gesture'); el.textContent=t; el.classList.add('show'); clearTimeout(this._gt); this._gt=setTimeout(()=>el.classList.remove('show'),500); }
  _indicator(t){ const el=document.getElementById('indicator'); el.textContent=t; el.classList.add('show'); clearTimeout(this._it); this._it=setTimeout(()=>el.classList.remove('show'),700); }
  _showBuffering(on){ document.getElementById('buffering').classList.toggle('on',!!on); }
  _setTitle(t){ document.getElementById('p-title').textContent=t; }
  _toast(m){ const el=document.getElementById('toast'); el.textContent=m; el.hidden=false; clearTimeout(this._tt); this._tt=setTimeout(()=>el.hidden=true,2600); }
  _destroyHls(){ if(this.hls){ try{this.hls.destroy();}catch{} this.hls=null; } }
}

/* ---------------- subtitle parsing (VTT + SRT) ---------------- */
function parseSubs(text){
  const out=[]; let blocks=text.replace(/\r/g,'').split(/\n\s*\n/);
  for(let b of blocks){
    const lines=b.split('\n').filter(l=>l.trim().length);
    if(!lines.length) continue;
    let i=0;
    if(/^\d+$/.test(lines[0])) i=1;            // SRT index
    if(/^WEBVTT/.test(lines[0])) i=1;
    const tc=lines[i] && lines[i].match(/(\d{1,2}:)?\d{1,2}:\d{2}[:.,]\d{1,3}\s*-->\s*(\d{1,2}:)?\d{1,2}:\d{2}[:.,]\d{1,3}/);
    if(!tc) continue;
    const [a,bb]=lines[i].split('-->');
    const start=toSec(a), end=toSec(bb);
    const txt=lines.slice(i+1).join('\n').replace(/<[^>]+>/g,''); // strip tags
    if(isFinite(start)&&isFinite(end)) out.push({start,end,text:txt});
  }
  return out.sort((x,y)=>x.start-y.start);
}
function toSec(s){ s=s.trim().split(/\s/)[0].replace(',','.'); const p=s.split(':'); let r=0; while(p.length){ r=r*60+parseFloat(p.shift()||0); } return r; }
function esc(s){ return String(s||'').replace(/[&<>]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;'}[c])); }
