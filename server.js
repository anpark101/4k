// 4K — personal debrid / instant torrent streaming server
// Paste a magnet link on your phone -> the server downloads it at datacenter
// speed and streams it back to you over HTTPS (browser, VLC, MX Player, Infuse…).

import crypto from 'node:crypto'
import fs from 'node:fs'
import fsp from 'node:fs/promises'
import path from 'node:path'
import os from 'node:os'
import { spawn, execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import express from 'express'
import WebTorrent from 'webtorrent'

const __dirname = path.dirname(fileURLToPath(import.meta.url))

// ───────────────────────────── config ─────────────────────────────
const env = (k, d) => (process.env[k] === undefined || process.env[k] === '' ? d : process.env[k])
const CFG = {
  port: Number(env('PORT', 8080)),
  host: env('HOST', '0.0.0.0'),
  dataDir: path.resolve(env('DATA_DIR', path.join(__dirname, 'data'))),
  torrentPort: Number(env('TORRENT_PORT', 6881)),
  keepHours: Number(env('KEEP_HOURS', 48)), // auto-delete torrents not watched for this long
  minFreeGB: Number(env('MIN_FREE_GB', 3)), // keep at least this much disk free
  uploadLimitKB: Number(env('UPLOAD_LIMIT_KB', 0)), // 0 = unlimited
  maxConns: Number(env('MAX_CONNS', 80))
}
let PASSWORD = env('PASSWORD', '')
const DL_DIR = path.join(CFG.dataDir, 'downloads')
const META_DIR = path.join(CFG.dataDir, 'torrents')
const STATE_FILE = path.join(CFG.dataDir, 'state.json')
fs.mkdirSync(DL_DIR, { recursive: true })
fs.mkdirSync(META_DIR, { recursive: true })

if (!PASSWORD) {
  PASSWORD = crypto.randomBytes(6).toString('base64url')
  console.warn(`\n[4K] No PASSWORD set. Temporary password for this run: ${PASSWORD}\n`)
}

// Secret used to sign sessions & file links. Changing PASSWORD invalidates old links.
const SALT_FILE = path.join(CFG.dataDir, 'secret')
if (!fs.existsSync(SALT_FILE)) fs.writeFileSync(SALT_FILE, crypto.randomBytes(32).toString('hex'), { mode: 0o600 })
// A password changed from the web UI is stored here and wins over the PASSWORD env var
const PASS_FILE = path.join(CFG.dataDir, 'password')
try { const p = fs.readFileSync(PASS_FILE, 'utf8').trim(); if (p) PASSWORD = p } catch {}
let KEY, SESSION
const sign = (s, len = 32) => crypto.createHmac('sha256', KEY).update(s).digest('base64url').slice(0, len)
function rekey () {
  KEY = crypto.createHash('sha256').update(fs.readFileSync(SALT_FILE, 'utf8') + '|' + PASSWORD).digest()
  SESSION = sign('session-v1', 43)
}
rekey()
const safeEq = (a, b) => {
  const A = Buffer.from(String(a)); const B = Buffer.from(String(b))
  return A.length === B.length && crypto.timingSafeEqual(A, B)
}
const fileToken = (hash, idx) => sign(`f:${hash}:${idx}`, 22)
const playlistToken = (hash) => sign(`p:${hash}`, 22)

// ffmpeg is optional (used for "compatibility mode" playback of MKV/AVI/etc in the browser)
const hasBin = (b) => { try { execFileSync(b, ['-version'], { stdio: 'ignore' }); return true } catch { return false } }
const FFMPEG = hasBin('ffmpeg') && hasBin('ffprobe')

// ───────────────────────────── torrent client ─────────────────────────────
const client = new WebTorrent({
  torrentPort: CFG.torrentPort,
  dhtPort: CFG.torrentPort + 1, // uTP already uses UDP on torrentPort
  maxConns: CFG.maxConns,
  natUpnp: false,
  natPmp: false,
  lsd: false,
  uploadLimit: CFG.uploadLimitKB > 0 ? CFG.uploadLimitKB * 1024 : -1
})
client.on('error', (err) => {
  console.error('[client error]', err?.message || err)
  // a fatal client error (e.g. port already in use) destroys the client: exit so the service manager restarts us
  if (client.destroyed) { saveStateSync(); setTimeout(() => process.exit(1), 500) }
})

/** infoHash -> { magnet, addedAt, lastUsed, full, streams } */
const meta = new Map()

const now = () => Date.now()
let saveTimer = null
const stateJSON = () => JSON.stringify([...meta].map(([hash, m]) => ({ hash, magnet: m.magnet, addedAt: m.addedAt, lastUsed: m.lastUsed, full: m.full, picked: [...(m.picked || [])] })), null, 1)
function saveState () {
  clearTimeout(saveTimer)
  saveTimer = setTimeout(async () => {
    try { await fsp.writeFile(STATE_FILE + '.tmp', stateJSON()); await fsp.rename(STATE_FILE + '.tmp', STATE_FILE) } catch (e) { console.error('save failed', e.message) }
  }, 500)
}
function saveStateSync () {
  clearTimeout(saveTimer)
  try { fs.writeFileSync(STATE_FILE, stateJSON()) } catch {}
}

function wireTorrent (torrent, m) {
  torrent.on('error', (err) => {
    console.error('[torrent error]', torrent.infoHash || '', err?.message || err)
    m.error = String(err?.message || err)
  })
  torrent.on('warning', () => {})
  torrent.once('infoHash', () => {})
  torrent.once('ready', async () => {
    m.error = null
    // keep a copy of the .torrent so restarts don't need to re-fetch metadata
    try {
      const f = path.join(META_DIR, torrent.infoHash + '.torrent')
      if (!fs.existsSync(f) && torrent.torrentFile) await fsp.writeFile(f, torrent.torrentFile)
    } catch {}
    applySelection(torrent, m)
    saveState()
  })
}

function applySelection (torrent, m) {
  if (!torrent.ready) return
  if (m.full) {
    torrent.files.forEach(f => f.select())
  } else {
    torrent.files.forEach((f, i) => { if (m.picked?.has(i)) f.select() })
  }
}

function addTorrent (id, opts = {}) {
  return new Promise((resolve, reject) => {
    const m = { magnet: null, addedAt: opts.addedAt || now(), lastUsed: opts.lastUsed || now(), full: !!opts.full, picked: new Set(opts.picked || []), streams: 0, error: null }
    let torrent
    try {
      torrent = client.add(id, { path: DL_DIR, deselect: true, destroyStoreOnDestroy: false })
    } catch (e) { return reject(e) }

    let settled = false
    const fail = (err) => {
      if (settled) return
      settled = true
      // adding something we already have -> just return the existing one
      const existing = torrent?.infoHash && client.torrents.find(t => t.infoHash === torrent.infoHash && t !== torrent)
      if (existing && meta.has(existing.infoHash)) { meta.get(existing.infoHash).lastUsed = now(); return resolve({ hash: existing.infoHash, duplicate: true }) }
      reject(err)
    }
    torrent.once('error', fail)
    const onHash = () => {
      if (settled) return
      const hash = torrent.infoHash
      const existing = meta.get(hash)
      if (existing && client.torrents.find(t => t.infoHash === hash && t !== torrent)) {
        settled = true
        existing.lastUsed = now()
        return resolve({ hash, duplicate: true })
      }
      m.magnet = torrent.magnetURI || (typeof id === 'string' && id.startsWith('magnet:') ? id : `magnet:?xt=urn:btih:${hash}`)
      meta.set(hash, m)
      wireTorrent(torrent, m)
      saveState()
      settled = true
      resolve({ hash, duplicate: false })
    }
    if (torrent.infoHash) onHash(); else torrent.once('infoHash', onHash)
    setTimeout(() => fail(new Error('Could not read that magnet / torrent.')), 30000)
  })
}

async function removeTorrent (hash, deleteFiles = true) {
  const t = client.torrents.find(x => x.infoHash === hash)
  meta.delete(hash)
  saveState()
  if (t) await new Promise(res => { client.remove(t, { destroyStore: deleteFiles }, () => res()).catch(() => res()) })
  try { await fsp.rm(path.join(META_DIR, hash + '.torrent'), { force: true }) } catch {}
  // destroyStore removes files, but also clean any empty leftover folder
  if (deleteFiles && t?.name) {
    const p = path.join(DL_DIR, t.name)
    if (p.startsWith(DL_DIR + path.sep)) { try { await fsp.rm(p, { recursive: true, force: true }) } catch {} }
  }
}

async function restore () {
  let list = []
  try { list = JSON.parse(await fsp.readFile(STATE_FILE, 'utf8')) } catch { return }
  for (const s of list) {
    const tf = path.join(META_DIR, s.hash + '.torrent')
    const id = fs.existsSync(tf) ? fs.readFileSync(tf) : s.magnet
    try { await addTorrent(id, s) } catch (e) { console.error('restore failed', s.hash, e.message) }
  }
  console.log(`[4K] restored ${meta.size} torrent(s)`)
}

// ───────────────────────────── helpers ─────────────────────────────
const EXT_MIME = {
  mp4: 'video/mp4', m4v: 'video/mp4', mkv: 'video/x-matroska', webm: 'video/webm', avi: 'video/x-msvideo', mov: 'video/quicktime',
  wmv: 'video/x-ms-wmv', flv: 'video/x-flv', ts: 'video/mp2t', m2ts: 'video/mp2t', mpg: 'video/mpeg', mpeg: 'video/mpeg', ogv: 'video/ogg', '3gp': 'video/3gpp',
  mp3: 'audio/mpeg', m4a: 'audio/mp4', aac: 'audio/aac', flac: 'audio/flac', ogg: 'audio/ogg', opus: 'audio/ogg', wav: 'audio/wav',
  srt: 'text/plain; charset=utf-8', vtt: 'text/vtt; charset=utf-8', ass: 'text/plain; charset=utf-8', ssa: 'text/plain; charset=utf-8',
  jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', txt: 'text/plain; charset=utf-8', nfo: 'text/plain; charset=utf-8', pdf: 'application/pdf', epub: 'application/epub+zip'
}
const extOf = (n) => (n.split('.').pop() || '').toLowerCase()
const mimeOf = (n) => EXT_MIME[extOf(n)] || 'application/octet-stream'
const kindOf = (n) => {
  const m = mimeOf(n); const e = extOf(n)
  if (/sample/i.test(n) && m.startsWith('video/')) return 'sample'
  if (m.startsWith('video/')) return 'video'
  if (m.startsWith('audio/')) return 'audio'
  if (['srt', 'vtt', 'ass', 'ssa'].includes(e)) return 'subtitle'
  if (m.startsWith('image/')) return 'image'
  return 'other'
}
const getTorrent = (hash) => client.torrents.find(t => t.infoHash === hash)
const touch = (hash) => { const m = meta.get(hash); if (m) { m.lastUsed = now(); saveState() } }

function fileUrl (hash, idx, name) {
  return `/f/${hash}/${idx}/${fileToken(hash, idx)}/${encodeURIComponent(name)}`
}

function torrentJSON (t) {
  const m = meta.get(t.infoHash) || {}
  const files = t.ready
    ? t.files.map((f, i) => ({
      idx: i,
      name: f.name,
      path: f.path,
      length: f.length,
      progress: f.progress,
      kind: kindOf(f.name),
      ext: extOf(f.name),
      picked: !!m.full || !!m.picked?.has(i),
      url: fileUrl(t.infoHash, i, f.name)
    }))
    : []
  return {
    hash: t.infoHash,
    name: t.name || (m.magnet && new URLSearchParams(m.magnet.split('?')[1] || '').get('dn')) || t.infoHash,
    ready: !!t.ready,
    error: m.error || null,
    length: t.length || 0,
    downloaded: t.downloaded || 0,
    progress: t.progress || 0,
    done: !!t.done,
    downloadSpeed: t.downloadSpeed || 0,
    uploadSpeed: t.uploadSpeed || 0,
    peers: t.numPeers || 0,
    full: !!m.full,
    streams: m.streams || 0,
    addedAt: m.addedAt,
    lastUsed: m.lastUsed,
    expiresAt: m.lastUsed ? m.lastUsed + CFG.keepHours * 3600e3 : null,
    playlist: `/m3u/${t.infoHash}/${playlistToken(t.infoHash)}/${encodeURIComponent((t.name || 'playlist').slice(0, 60))}.m3u`,
    files
  }
}

async function diskInfo () {
  try {
    const s = await fsp.statfs(CFG.dataDir)
    return { free: s.bavail * s.bsize, total: s.blocks * s.bsize }
  } catch { return { free: 0, total: 0 } }
}

// ───────────────────────────── web app ─────────────────────────────
const app = express()
app.set('trust proxy', 'loopback')
app.disable('x-powered-by')

const parseCookies = (req) => Object.fromEntries((req.headers.cookie || '').split(';').map(c => c.trim().split('=')).filter(p => p[0]).map(([k, ...v]) => [k, decodeURIComponent(v.join('='))]))
const authed = (req) => safeEq(parseCookies(req).k4 || '', SESSION)
const requireAuth = (req, res, next) => authed(req) ? next() : res.status(401).json({ error: 'Please log in' })

// very small brute-force guard
const attempts = new Map()
app.post('/api/login', express.json({ limit: '10kb' }), (req, res) => {
  const ip = req.ip
  const a = attempts.get(ip) || { n: 0, t: now() }
  if (now() - a.t > 10 * 60e3) { a.n = 0; a.t = now() }
  if (a.n >= 10) return res.status(429).json({ error: 'Too many tries. Wait 10 minutes.' })
  if (!safeEq(String(req.body?.password || ''), PASSWORD)) {
    a.n++; attempts.set(ip, a)
    return res.status(401).json({ error: 'Wrong password' })
  }
  attempts.delete(ip)
  const secure = req.secure ? '; Secure' : ''
  res.setHeader('Set-Cookie', `k4=${SESSION}; Path=/; HttpOnly; SameSite=Lax; Max-Age=31536000${secure}`)
  res.json({ ok: true })
})
app.post('/api/password', express.json({ limit: '10kb' }), (req, res) => {
  if (!authed(req)) return res.status(401).json({ error: 'Please log in' })
  const { current, next } = req.body || {}
  if (!safeEq(String(current || ''), PASSWORD)) return res.status(400).json({ error: 'Current password is wrong' })
  if (String(next || '').length < 6) return res.status(400).json({ error: 'New password must be at least 6 characters' })
  PASSWORD = String(next)
  fs.writeFileSync(PASS_FILE, PASSWORD, { mode: 0o600 })
  rekey() // old sessions and old file links stop working
  const secure = req.secure ? '; Secure' : ''
  res.setHeader('Set-Cookie', `k4=${SESSION}; Path=/; HttpOnly; SameSite=Lax; Max-Age=31536000${secure}`)
  res.json({ ok: true })
})
app.post('/api/logout', (req, res) => {
  res.setHeader('Set-Cookie', 'k4=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0')
  res.json({ ok: true })
})
app.get('/api/me', (req, res) => res.json({ authed: authed(req) }))

app.get('/api/torrents', requireAuth, async (req, res) => {
  const list = client.torrents.filter(t => meta.has(t.infoHash)).map(torrentJSON).sort((a, b) => b.addedAt - a.addedAt)
  res.json({
    torrents: list,
    stats: { down: client.downloadSpeed, up: client.uploadSpeed, disk: await diskInfo(), ffmpeg: FFMPEG, keepHours: CFG.keepHours }
  })
})

app.post('/api/torrents', requireAuth, express.json({ limit: '15mb' }), async (req, res) => {
  try {
    let id
    const { magnet, torrentBase64 } = req.body || {}
    if (torrentBase64) {
      id = Buffer.from(String(torrentBase64), 'base64')
      if (id.length < 20) throw new Error('That .torrent file looks empty.')
    } else {
      id = String(magnet || '').trim()
      const hashOnly = id.match(/^[a-f0-9]{40}$/i) || id.match(/^[a-z2-7]{32}$/i)
      if (hashOnly) id = `magnet:?xt=urn:btih:${id}`
      if (!/^magnet:\?/i.test(id) && !/^https?:\/\//i.test(id)) throw new Error('Paste a magnet link (starts with magnet:?) or a link to a .torrent file.')
    }
    const r = await addTorrent(id, { full: !!req.body.full })
    res.json(r)
  } catch (e) {
    res.status(400).json({ error: e.message || String(e) })
  }
})

app.delete('/api/torrents/:hash', requireAuth, async (req, res) => {
  await removeTorrent(req.params.hash, true)
  res.json({ ok: true })
})

// download everything to the server ("debrid" mode) or go back to stream-only
app.post('/api/torrents/:hash/full', requireAuth, express.json(), (req, res) => {
  const t = getTorrent(req.params.hash); const m = meta.get(req.params.hash)
  if (!t || !m) return res.status(404).json({ error: 'Not found' })
  m.full = !!req.body?.full
  m.lastUsed = now()
  if (t.ready) {
    if (m.full) applySelection(t, m)
    else { t.files.forEach((f, i) => { if (!m.picked.has(i)) f.deselect() }) }
  }
  saveState()
  res.json({ ok: true })
})

// pick a single file to fully cache on the server
app.post('/api/torrents/:hash/files/:idx/pick', requireAuth, express.json(), (req, res) => {
  const t = getTorrent(req.params.hash); const m = meta.get(req.params.hash)
  const idx = Number(req.params.idx)
  if (!t || !m || !t.ready || !t.files[idx]) return res.status(404).json({ error: 'Not found' })
  if (req.body?.pick) { m.picked.add(idx); t.files[idx].select() } else { m.picked.delete(idx); if (!m.full) t.files[idx].deselect() }
  m.lastUsed = now()
  saveState()
  res.json({ ok: true })
})

// Probe a file (duration + codecs) so the player can decide if the browser can play it natively
app.get('/api/probe/:hash/:idx', requireAuth, (req, res) => {
  if (!FFMPEG) return res.json({ ffmpeg: false })
  const t = getTorrent(req.params.hash); const idx = Number(req.params.idx)
  if (!t?.ready || !t.files[idx]) return res.status(404).json({ error: 'Not found' })
  const url = `http://127.0.0.1:${CFG.port}${fileUrl(t.infoHash, idx, t.files[idx].name)}`
  const p = spawn('ffprobe', ['-v', 'error', '-print_format', 'json', '-show_format', '-show_streams', url])
  let out = ''
  const timer = setTimeout(() => p.kill('SIGKILL'), 45000)
  p.stdout.on('data', d => { out += d })
  p.on('close', () => {
    clearTimeout(timer)
    try {
      const j = JSON.parse(out)
      const v = j.streams.find(s => s.codec_type === 'video' && !s.disposition?.attached_pic)
      const audios = j.streams.filter(s => s.codec_type === 'audio').map(s => ({ index: s.index, codec: s.codec_name, lang: s.tags?.language || '', title: s.tags?.title || '', channels: s.channels }))
      const subs = j.streams.filter(s => s.codec_type === 'subtitle').map(s => ({ index: s.index, codec: s.codec_name, lang: s.tags?.language || '', title: s.tags?.title || '' }))
      res.json({ ffmpeg: true, duration: Number(j.format?.duration) || 0, container: j.format?.format_name, video: v ? { codec: v.codec_name, width: v.width, height: v.height, pix: v.pix_fmt, profile: v.profile } : null, audios, subs })
    } catch { res.json({ ffmpeg: true, error: 'probe failed' }) }
  })
})

// The core: byte-range streaming of any file in a torrent. Token in URL so it
// works in VLC / MX Player / Infuse / download managers without cookies.
function streamFile (req, res) {
  const { hash, idx, token } = req.params
  if (!safeEq(token, fileToken(hash, idx))) return res.status(403).send('Bad link')
  const t = getTorrent(hash)
  if (!t) return res.status(404).send('This torrent was removed from your server. Add it again.')
  if (!t.ready) return res.status(503).set('Retry-After', '3').send('Still fetching torrent info, try again in a few seconds')
  const file = t.files[Number(idx)]
  if (!file) return res.status(404).send('No such file')

  const m = meta.get(hash)
  touch(hash)
  const size = file.length
  res.setHeader('Accept-Ranges', 'bytes')
  res.setHeader('Content-Type', mimeOf(file.name).replace('video/x-matroska', req.query.mkvAsWebm ? 'video/webm' : 'video/x-matroska'))
  res.setHeader('Cache-Control', 'no-store')
  const disp = req.query.dl ? 'attachment' : 'inline'
  res.setHeader('Content-Disposition', `${disp}; filename*=UTF-8''${encodeURIComponent(file.name)}`)
  res.setHeader('Access-Control-Allow-Origin', '*')

  let start = 0; let end = size - 1
  const range = req.headers.range
  if (range) {
    const mm = /bytes=(\d*)-(\d*)/.exec(range)
    if (mm) {
      if (mm[1] === '' && mm[2] !== '') { start = Math.max(0, size - Number(mm[2])) } else {
        start = Number(mm[1] || 0)
        if (mm[2] !== '') end = Math.min(Number(mm[2]), size - 1)
      }
    }
    if (start >= size || start > end) {
      res.status(416).setHeader('Content-Range', `bytes */${size}`)
      return res.end()
    }
    res.status(206)
    res.setHeader('Content-Range', `bytes ${start}-${end}/${size}`)
  }
  res.setHeader('Content-Length', end - start + 1)
  if (req.method === 'HEAD' || size === 0) return res.end()

  if (m) m.streams++
  const stream = file.createReadStream({ start, end })
  let closed = false
  const done = () => {
    if (closed) return
    closed = true
    if (m) { m.streams = Math.max(0, m.streams - 1); m.lastUsed = now() }
    stream.destroy()
  }
  stream.on('error', done)
  res.on('close', done)
  stream.pipe(res)
}
app.get('/f/:hash/:idx/:token/:name', streamFile) // (also answers HEAD)

// Subtitles: .srt -> .vtt for the browser player
app.get('/sub/:hash/:idx/:token/sub.vtt', async (req, res) => {
  const { hash, idx, token } = req.params
  if (!safeEq(token, fileToken(hash, idx))) return res.status(403).end()
  const t = getTorrent(hash); const file = t?.ready && t.files[Number(idx)]
  if (!file || file.length > 10 * 1024 * 1024) return res.status(404).end()
  try {
    let text = Buffer.from(await file.arrayBuffer()).toString('utf8').replace(/^\uFEFF/, '').replace(/\r/g, '')
    if (extOf(file.name) === 'srt') text = 'WEBVTT\n\n' + text.replace(/(\d\d:\d\d:\d\d),(\d\d\d)/g, '$1.$2')
    // ?shift=SECONDS moves subtitles earlier (used when compatibility mode starts mid-file)
    const shift = Number(req.query.shift) || 0
    if (shift) {
      text = text.replace(/(?:(\d+):)?(\d\d):(\d\d)\.(\d\d\d)/g, (_, h, m, sec, ms) => {
        let t = Math.max(0, (Number(h || 0) * 3600 + Number(m) * 60 + Number(sec)) * 1000 + Number(ms) - shift * 1000)
        const H = Math.floor(t / 3600e3); t -= H * 3600e3
        const M = Math.floor(t / 60e3); t -= M * 60e3
        const S = Math.floor(t / 1000); const MS = Math.round(t - S * 1000)
        return `${String(H).padStart(2, '0')}:${String(M).padStart(2, '0')}:${String(S).padStart(2, '0')}.${String(MS).padStart(3, '0')}`
      })
    }
    res.type('text/vtt').send(text)
  } catch { res.status(500).end() }
})

// M3U playlist of all videos in a torrent — great for binge-watching in VLC
app.get('/m3u/:hash/:token/:name', (req, res) => {
  const { hash, token } = req.params
  if (!safeEq(token, playlistToken(hash))) return res.status(403).end()
  const t = getTorrent(hash)
  if (!t?.ready) return res.status(404).end()
  const base = `${req.protocol}://${req.get('host')}`
  const vids = t.files.map((f, i) => ({ f, i })).filter(x => ['video', 'audio'].includes(kindOf(x.f.name))).sort((a, b) => a.f.path.localeCompare(b.f.path, undefined, { numeric: true }))
  let out = '#EXTM3U\n'
  for (const { f, i } of vids) out += `#EXTINF:-1,${f.name}\n${base}${fileUrl(hash, i, f.name)}\n`
  res.type('audio/x-mpegurl').setHeader('Content-Disposition', `inline; filename="playlist.m3u"`)
  res.send(out)
})

// Compatibility mode: remux/transcode on the fly to fragmented MP4 so MKV/AVI/HEVC/AC3
// files play right inside the phone browser. Seeking is done with ?start=seconds.
const activeTranscodes = new Set()
app.get('/tc/:hash/:idx/:token/video.mp4', (req, res) => {
  const { hash, idx, token } = req.params
  if (!FFMPEG) return res.status(501).send('ffmpeg not installed on server')
  if (!safeEq(token, fileToken(hash, idx))) return res.status(403).end()
  const t = getTorrent(hash); const file = t?.ready && t.files[Number(idx)]
  if (!file) return res.status(404).end()
  touch(hash)
  const start = Math.max(0, Number(req.query.start) || 0)
  const vmode = req.query.v === 'copy' ? 'copy' : req.query.v === 'hevc' ? 'hevc' : 'x264'
  const audio = req.query.a !== undefined ? `0:${Number(req.query.a)}` : '0:a:0?'
  const input = `http://127.0.0.1:${CFG.port}${fileUrl(hash, idx, file.name)}`
  const args = ['-hide_banner', '-loglevel', 'error', '-ss', String(start), '-i', input, '-map', '0:v:0', '-map', audio, '-sn', '-dn']
  if (vmode === 'copy') args.push('-c:v', 'copy')
  else if (vmode === 'hevc') args.push('-c:v', 'copy', '-tag:v', 'hvc1')
  else args.push('-c:v', 'libx264', '-preset', 'veryfast', '-crf', '23', '-vf', "scale=-2:'min(720,ih)'", '-pix_fmt', 'yuv420p', '-g', '60')
  args.push('-c:a', 'aac', '-ac', '2', '-b:a', '160k', '-movflags', 'frag_keyframe+empty_moov+default_base_moof', '-f', 'mp4', 'pipe:1')

  // only one transcode at a time per server (protects small free VMs)
  for (const p of activeTranscodes) { try { p.kill('SIGKILL') } catch {} }
  const ff = spawn('ffmpeg', args, { stdio: ['ignore', 'pipe', 'pipe'] })
  activeTranscodes.add(ff)
  const m = meta.get(hash); if (m) m.streams++
  res.setHeader('Content-Type', 'video/mp4')
  res.setHeader('Cache-Control', 'no-store')
  ff.stdout.pipe(res)
  let err = ''
  ff.stderr.on('data', d => { err += d; if (err.length > 4000) err = err.slice(-4000) })
  const cleanup = () => {
    activeTranscodes.delete(ff)
    try { ff.kill('SIGKILL') } catch {}
    if (m) { m.streams = Math.max(0, m.streams - 1); m.lastUsed = now() }
  }
  ff.on('close', (code) => { if (code && err) console.error('[ffmpeg]', err.trim().split('\n').slice(-3).join(' | ')); cleanup(); res.end() })
  res.on('close', cleanup)
})

app.get('/healthz', (req, res) => res.send('ok'))

app.use(express.static(path.join(__dirname, 'public'), {
  setHeaders: (res, p) => { if (p.endsWith('.html') || p.endsWith('sw.js')) res.setHeader('Cache-Control', 'no-cache') }
}))

// ───────────────────────────── housekeeping ─────────────────────────────
async function cleanup () {
  try {
    const nowMs = now()
    // 1) forget torrents nobody watched for KEEP_HOURS
    for (const [hash, m] of meta) {
      if (m.streams > 0) continue
      if (CFG.keepHours > 0 && nowMs - m.lastUsed > CFG.keepHours * 3600e3) {
        console.log('[cleanup] expired', hash)
        await removeTorrent(hash, true)
      }
    }
    // 2) keep disk from filling up: drop least-recently-used idle torrents
    let { free } = await diskInfo()
    const minFree = CFG.minFreeGB * 1024 ** 3
    if (free && free < minFree) {
      const idle = [...meta.entries()].filter(([, m]) => m.streams === 0).sort((a, b) => a[1].lastUsed - b[1].lastUsed)
      for (const [hash] of idle) {
        if (free >= minFree) break
        console.log('[cleanup] low disk, removing', hash)
        await removeTorrent(hash, true)
        free = (await diskInfo()).free
      }
      // still full? pause full downloads so streaming keeps working
      if (free < minFree / 2) {
        for (const t of client.torrents) { const m = meta.get(t.infoHash); if (m?.full && !t.done) { m.full = false; t.files.forEach((f, i) => { if (!m.picked.has(i)) f.deselect() }) } }
      }
    }
  } catch (e) { console.error('cleanup error', e.message) }
}
setInterval(cleanup, 60e3).unref()

// ───────────────────────────── start ─────────────────────────────
await restore()
app.listen(CFG.port, CFG.host, () => {
  console.log(`[4K] listening on http://${CFG.host}:${CFG.port}  (data: ${CFG.dataDir}, ffmpeg: ${FFMPEG ? 'yes' : 'no'}, cpus: ${os.cpus().length})`)
})

const shutdown = () => { console.log('[4K] shutting down'); saveStateSync(); if (client.destroyed) process.exit(0); client.destroy(() => process.exit(0)); setTimeout(() => process.exit(0), 3000).unref() }
process.on('SIGINT', shutdown)
process.on('SIGTERM', shutdown)
process.on('unhandledRejection', (e) => console.error('[unhandled]', e?.message || e))
