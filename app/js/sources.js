// Source registry. Each source exposes:
//   search(q)  -> Promise<Result[]>      Result: {id,title,poster,year,desc,kind:'movie'|'series'}
//   details(id)-> Promise<{title,poster,desc,seasons:[{name,episodes:[{id,title}]}]}>
//   stream(ep) -> Promise<{url, headers?, subtitles?}>   ep = episode id (or movie id)
import { store } from './store.js';

const proxyBase = () => (store.get('proxy') || '').trim().replace(/\/+$/, '');
const isUrl = (s) => /^(https?:\/\/)/i.test(s.trim());

async function api(path, params = {}) {
  const base = proxyBase();
  // Use an explicitly configured proxy, else fall back to same-origin when the
  // app is being served by our Node proxy server (it injects __SF_HAS_PROXY__).
  const url = base
    ? new URL(base + path)
    : (window.__SF_HAS_PROXY__ ? new URL(path, location.origin) : null);
  if (!url) throw new Error('NO_PROXY');
  for (const [k, v] of Object.entries(params)) url.searchParams.set(k, v);
  const r = await fetch(url.toString());
  if (!r.ok) throw new Error('PROXY_' + r.status);
  return r.json();
}

/* ---------------- DEMO (always works, uses public test streams) ---------------- */
const DEMO = [
  { id: 'demo-bbb', title: 'Big Buck Bunny (HLS demo)', year: '2008', kind: 'movie',
    poster: 'https://peach.blender.org/wp-content/uploads/title_anouncement.jpg',
    stream: { url: 'https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8' } },
  { id: 'demo-sintel', title: 'Sintel (MP4 demo)', year: '2010', kind: 'movie',
    poster: 'https://durian.blender.org/wp-content/uploads/2010/06/05.8b_comp_000272.jpg',
    stream: { url: 'https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4' } },
  { id: 'demo-tears', title: 'Tears of Steel (HLS multi-bitrate)', year: '2012', kind: 'movie',
    poster: 'https://mango.blender.org/wp-content/uploads/2013/03/server-room.jpg',
    stream: { url: 'https://test-streams.mux.dev/pts_shift/master.m3u8' } },
];

const demoSource = {
  id: 'demo', name: 'Demo', type: 'demo',
  async search(q) {
    if (!q) return DEMO;
    const t = q.toLowerCase();
    return DEMO.filter(d => d.title.toLowerCase().includes(t));
  },
  async details(id) {
    const m = DEMO.find(d => d.id === id);
    return { title: m.title, poster: m.poster, desc: 'Public test stream used to verify StreamFix playback.',
      seasons: [{ name: 'Movie', episodes: [{ id: m.id, title: m.title }] }] };
  },
  async stream(epId) {
    const m = DEMO.find(d => d.id === epId);
    return { ...m.stream };
  },
};

/* ---------------- MANUAL (paste a link) ---------------- */
const manualSource = {
  id: 'manual', name: 'Paste link', type: 'manual',
  async search(q) {
    if (isUrl(q)) {
      const u = q.trim();
      const title = decodeURIComponent(u.split('/').pop().split('?')[0]) || u;
      return [{ id: 'man:' + btoa(unescape(encodeURIComponent(u))).replace(/=+$/,''),
        title: '▶ ' + title, poster: '', year: '', kind: 'movie', _url: u }];
    }
    return [];
  },
  async details(id) {
    const item = this._pending;
    return { title: item?.title || 'Video', poster: item?.poster || '', desc: '',
      seasons: [{ name: 'Video', episodes: [{ id, title: item?.title || 'Play' }] }] };
  },
  async stream(epId) {
    // epId may be 'man:<b64>' or a raw stored url
    let url = epId;
    if (epId.startsWith('man:')) {
      url = decodeURIComponent(escape(atob(epId.slice(4))));
    }
    // If it's a host page (not a direct file), try to resolve via proxy.
    if (!/\.(m3u8|mp4|mkv|webm|m4v|mov|mpd)(\?|$)/i.test(url)) {
      try { const r = await api('/api/resolve', { url }); if (r.url) url = r.url; } catch {}
    }
    return { url };
  },
  setPending(item) { this._pending = item; },
};

/* ---------------- 4KHDhub (via optional proxy) ---------------- */
const fourKHDHubSource = {
  id: 'fourkhdhub', name: '4KHDhub', type: 'scrape',
  async search(q) {
    if (!q) return [];
    try {
      const data = await api('/api/4khdhub/search', { q });
      return (data.results || []).map(r => ({ ...r, id: '4k:' + r.href }));
    } catch (e) {
      if (String(e.message).includes('NO_PROXY'))
        throw new Error('NO_PROXY: 4KHDhub search needs the proxy enabled. Use “Paste link” or enable the proxy in settings.');
      throw e;
    }
  },
  async details(id) {
    const href = id.startsWith('4k:') ? id.slice(3) : id;
    const data = await api('/api/4khdhub/details', { href });
    return { title: data.title, poster: data.poster, desc: data.desc,
      seasons: data.seasons || [{ name: 'Movie', episodes: data.episodes || [] }] };
  },
  async stream(epId) {
    const href = epId.startsWith('4k:') ? epId.slice(3) : epId;
    const data = await api('/api/4khdhub/stream', { href });
    return { url: data.url, headers: data.headers || {}, subtitles: data.subtitles || [] };
  },
};

export const SOURCES = [demoSource, manualSource, fourKHDHubSource];
export const getSource = (id) => SOURCES.find(s => s.id === id) || demoSource;
