// =====================================================================
//  StreamFix proxy + scraper server  (zero dependencies, needs Node 18+)
//
//  What it does:
//   1. Serves the StreamFix PWA from ../app
//   2. /proxy?url=<video>&ref=<referer>&ua=<ua>
//        - Fetches the video server-side, forwards Range/Referer/UA/cookies
//        - Streams it back with CORS + Accept-Ranges  -> kills 2004 & enables seeking
//   3. /api/resolve?url=<page>   -> extracts a direct .m3u8/.mp4 link from a host page
//   4. /api/4khdhub/search|details|stream -> scrapes 4khdhub.dad (best-effort)
//
//  Run:  node proxy.js   then open  http://localhost:8080
// =====================================================================
import http from 'node:http';
import { Readable } from 'node:stream';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const APP_DIR = path.join(__dirname, '..', 'app');
const PORT = process.env.PORT || 8080;

const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36';
const cookies = new Map(); // host -> "k=v; ..."

function hostOf(u) { try { return new URL(u).host; } catch { return ''; } }
function storeCookies(host, list) {
  if (!host || !list || !list.length) return;
  const pairs = list.map(c => String(c).split(';')[0]);
  const prev = cookies.get(host) || '';
  const merged = prev ? [...new Set((prev.split('; ').concat(pairs)))] : pairs;
  cookies.set(host, merged.join('; '));
}
function getCookies(host) { return cookies.get(host) || ''; }

const MIME = { '.html':'text/html', '.css':'text/css', '.js':'text/javascript', '.mjs':'text/javascript',
  '.json':'application/json', '.svg':'image/svg+xml', '.png':'image/png', '.ico':'image/x-icon',
  '.webmanifest':'application/manifest+json' };

/* ---------------- static file serving ---------------- */
function serveStatic(req, res) {
  let p = decodeURIComponent(req.url.split('?')[0]);
  if (p === '/' || p === '') p = '/index.html';
  const file = path.join(APP_DIR, path.normalize(p));
  if (!file.startsWith(APP_DIR)) { res.writeHead(403); return res.end('forbidden'); }
  fs.readFile(file, (err, buf) => {
    if (err) { res.writeHead(404); return res.end('not found'); }
    let body = buf;
    // Inject the "this server is the proxy" flag so the app auto-enables same-origin proxying.
    if (file.endsWith('index.html')) {
      body = buf.toString().replace('</head>', '<script>window.__SF_HAS_PROXY__=true;</script></head>');
    }
    res.writeHead(200, { 'Content-Type': MIME[path.extname(file)] || 'application/octet-stream' });
    res.end(body);
  });
}

/* ---------------- generic video proxy ---------------- */
async function proxyVideo(req, res, url) {
  const ref = req.url.match(/[?&]ref=([^&]+)/);
  const ua = req.url.match(/[?&]ua=([^&]+)/);
  const target = decodeURIComponent(url);
  const host = hostOf(target);
  const headers = {
    'User-Agent': ua ? decodeURIComponent(ua[1]) : UA,
    'Referer': ref ? decodeURIComponent(ref[1]) : (new URL(target).origin + '/'),
    'Accept': '*/*',
    'Accept-Language': 'en-US,en;q=0.9',
  };
  const range = req.headers['range'];
  if (range) headers['Range'] = range;
  const ck = getCookies(host); if (ck) headers['Cookie'] = ck;

  const upstream = await fetch(target, { method: req.method, headers, redirect: 'follow' });
  storeCookies(host, upstream.headers.getSetCookie ? upstream.headers.getSetCookie() : []);

  const out = {
    'Content-Type': upstream.headers.get('content-type') || 'application/octet-stream',
    'Accept-Ranges': upstream.headers.get('accept-ranges') || 'bytes',
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Headers': '*',
    'Access-Control-Allow-Methods': 'GET, HEAD, OPTIONS',
    'Cache-Control': 'no-store',
  };
  if (upstream.headers.get('content-length')) out['Content-Length'] = upstream.headers.get('content-length');
  if (upstream.headers.get('content-range')) out['Content-Range'] = upstream.headers.get('content-range');
  res.writeHead(upstream.status, out);

  if (upstream.body && req.method !== 'HEAD') {
    Readable.fromWeb(upstream.body).pipe(res);
  } else { res.end(); }
}

/* ---------------- link resolver ---------------- */
async function resolve(req, res, target) {
  const html = await fetchPage(target);
  const links = [...html.matchAll(/(https?:\/\/[^\s"'<>]+\.(?:m3u8|mp4|mkv|webm|m4v|mov))(?:\?[^"'<>\s]*)?/gi)].map(m => m[1]);
  const direct = links[0] || '';
  res.writeHead(200, json()).end(JSON.stringify({ url: direct, found: links.length }));
}

/* ---------------- 4KHDhub scraping (best-effort) ---------------- */
const SITE = 'https://4khdhub.dad';
async function fetchPage(u, ref) {
  const host = hostOf(u);
  const r = await fetch(u, {
    headers: { 'User-Agent': UA, 'Referer': ref || (new URL(u).origin + '/'),
      'Accept': 'text/html,*/*', 'Accept-Language': 'en-US,en;q=0.9' },
  });
  storeCookies(host, r.headers.getSetCookie ? r.headers.getSetCookie() : []);
  return r.text();
}
function clean(s){ return (s||'').replace(/\s+/g,' ').trim(); }

async function khubSearch(q) {
  const html = await fetchPage(`${SITE}/?s=${encodeURIComponent(q)}`);
  const results = [];
  // Tolerant WordPress post matcher: anchor -> poster img -> title
  const re = /<a[^>]+href="(https:\/\/4khdhub\.dad\/[0-9]{4}\/[0-9]{2}\/[^"]+)"[^>]*>([\s\S]*?)<\/a>/g;
  let m;
  while ((m = re.exec(html)) && results.length < 40) {
    const href = m[1];
    const block = m[2];
    const img = block.match(/src="([^"]+\.(?:jpg|jpeg|png|webp))"/i);
    const title = clean((block.match(/alt="([^"]+)"/i) || block.match(/title="([^"]+)"/i) || [,''])[1])
                 || href.split('/').filter(Boolean).pop().replace(/-/g,' ');
    if (!results.find(r => r.href === href))
      results.push({ href, title, poster: img ? img[1] : '', year: '', kind: /series|episode/i.test(href) ? 'series' : 'movie' });
  }
  return { results };
}
async function khubDetails(href) {
  const html = await fetchPage(href);
  const title = clean((html.match(/<title>([^<]+)<\/title>/i) || [,''])[1]).replace(/[-–|].*$/,'') || href;
  const poster = (html.match(/<meta property="og:image" content="([^"]+)"/i) || [,''])[1] || '';
  const desc = clean((html.match(/<meta name="description" content="([^"]+)"/i) || [,''])[1] || '');
  // Try to find a player iframe / source pointing to hubcloud/hubstream/pixeldrain
  const embeds = [...html.matchAll(/src="(https?:\/\/(?:hubcloud|hubstream|hblinks|hdstream4u|hubdrive|pixeldrain|omg10)[^"]+)"/gi)].map(m=>m[1]);
  const episodes = embeds.length ? embeds.map((u,i)=>({ id: u, title: 'Source ' + (i+1) }))
                                  : [{ id: href, title: 'Open page' }];
  return { title, poster, desc, seasons: [{ name: 'Sources', episodes }] };
}
async function khubStream(href) {
  let url = href;
  // If it's a known host page, resolve to a direct file; otherwise treat as direct.
  if (/(hubcloud|hubstream|hblinks|hdstream4u|hubdrive|omg10)/i.test(href)) {
    try { const r = await resolveFetch(href); if (r) url = r; } catch {}
  }
  return { url, headers: { Referer: SITE + '/', 'User-Agent': UA } };
}
async function resolveFetch(u) {
  const html = await fetchPage(u);
  const links = [...html.matchAll(/(https?:\/\/[^\s"'<>]+\.(?:m3u8|mp4|mkv|webm|m4v|mov))(?:\?[^"'<>\s]*)?/gi)].map(m=>m[1]);
  return links[0] || '';
}

/* ---------------- helpers ---------------- */
function json(){ return { 'Content-Type':'application/json', 'Access-Control-Allow-Origin':'*' }; }
function send(res, obj){ res.writeHead(200, json()); res.end(JSON.stringify(obj)); }
function isApi(u){ return u.startsWith('/api/') || u.startsWith('/proxy'); }

/* ---------------- router ---------------- */
const server = http.createServer(async (req, res) => {
  try {
    const u = req.url;
    if (req.method === 'OPTIONS') {
      res.writeHead(204, { 'Access-Control-Allow-Origin':'*', 'Access-Control-Allow-Headers':'*', 'Access-Control-Allow-Methods':'GET,HEAD,OPTIONS' });
      return res.end();
    }
    if (u.startsWith('/proxy')) {
      const m = u.match(/[?&]url=([^&]+)/);
      if (!m) { res.writeHead(400); return res.end('missing url'); }
      return await proxyVideo(req, res, m[1]);
    }
    if (u.startsWith('/api/resolve')) {
      const m = u.match(/[?&]url=([^&]+)/);
      if (!m) { res.writeHead(400); return res.end('missing url'); }
      return await resolve(req, res, decodeURIComponent(m[1]));
    }
    if (u.startsWith('/api/4khdhub/search')) {
      const q = (u.match(/[?&]q=([^&]+)/)||[])[1];
      if (!q) return send(res, { results: [] });
      return send(res, await khubSearch(decodeURIComponent(q)));
    }
    if (u.startsWith('/api/4khdhub/details')) {
      const h = (u.match(/[?&]href=([^&]+)/)||[])[1];
      if (!h) return send(res, { title:'',seasons:[] });
      return send(res, await khubDetails(decodeURIComponent(h)));
    }
    if (u.startsWith('/api/4khdhub/stream')) {
      const h = (u.match(/[?&]href=([^&]+)/)||[])[1];
      if (!h) return send(res, { url:'' });
      return send(res, await khubStream(decodeURIComponent(h)));
    }
    if (isApi(u)) { res.writeHead(404); return res.end('not found'); }
    return serveStatic(req, res);
  } catch (e) {
    console.error(e);
    res.writeHead(500, { 'Content-Type':'application/json' });
    res.end(JSON.stringify({ error: String(e && e.message || e) }));
  }
});

server.listen(PORT, () => console.log(`StreamFix running: http://localhost:${PORT}`));
