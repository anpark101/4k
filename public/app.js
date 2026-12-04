// 4K front-end — plain JS, no build step.
const $ = (s, el = document) => el.querySelector(s)
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]))
const isAndroid = /Android/i.test(navigator.userAgent)
const isIOS = /iPhone|iPad|iPod/i.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)

function fmtBytes (n) {
  if (!n) return '0 B'
  const u = ['B', 'KB', 'MB', 'GB', 'TB']; let i = 0
  while (n >= 1024 && i < u.length - 1) { n /= 1024; i++ }
  return `${n.toFixed(n >= 100 || i === 0 ? 0 : 1)} ${u[i]}`
}
const fmtSpeed = (n) => fmtBytes(n) + '/s'
function fmtTime (s) {
  s = Math.max(0, Math.floor(s || 0))
  const h = Math.floor(s / 3600); const m = Math.floor(s % 3600 / 60); const ss = String(s % 60).padStart(2, '0')
  return h ? `${h}:${String(m).padStart(2, '0')}:${ss}` : `${m}:${ss}`
}
function fmtLeft (ms) {
  if (!ms || ms < 0) return 'soon'
  const h = Math.floor(ms / 3600e3)
  return h >= 1 ? `${h}h` : `${Math.max(1, Math.floor(ms / 60e3))}m`
}

let toastTimer
function toast (msg) {
  const t = $('#toast'); t.textContent = msg; t.classList.remove('hidden')
  clearTimeout(toastTimer); toastTimer = setTimeout(() => t.classList.add('hidden'), 2600)
}

async function api (path, opts = {}) {
  const res = await fetch(path, { credentials: 'same-origin', headers: opts.body ? { 'Content-Type': 'application/json' } : {}, ...opts, body: opts.body ? JSON.stringify(opts.body) : undefined })
  if (res.status === 401 && path !== '/api/login') { showLogin(); throw new Error('Please log in') }
  const data = await res.json().catch(() => ({}))
  if (!res.ok) throw new Error(data.error || `Error ${res.status}`)
  return data
}

async function copy (text) {
  try { await navigator.clipboard.writeText(text); toast('Link copied') } catch {
    const ta = document.createElement('textarea'); ta.value = text; document.body.appendChild(ta); ta.select()
    try { document.execCommand('copy'); toast('Link copied') } catch { prompt('Copy this link:', text) }
    ta.remove()
  }
}

// ───────────── incoming magnets (protocol handler / share sheet) ─────────────
;(function captureIncoming () {
  const q = new URLSearchParams(location.search)
  const raw = q.get('magnet') || q.get('text') || q.get('url') || q.get('title') || ''
  const m = raw.match(/magnet:\?[^\s"'<>]+/i) || raw.match(/https?:\/\/\S+\.torrent\S*/i)
  if (m) sessionStorage.setItem('pendingMagnet', m[0])
  if (q.toString()) history.replaceState(null, '', '/')
})()

// ───────────── login ─────────────
function showLogin () {
  stopPolling()
  $('#main').classList.add('hidden'); $('#login').classList.remove('hidden')
  setTimeout(() => $('#password').focus(), 50)
}
function showMain () {
  $('#login').classList.add('hidden'); $('#main').classList.remove('hidden')
  const pending = sessionStorage.getItem('pendingMagnet')
  if (pending) { sessionStorage.removeItem('pendingMagnet'); $('#magnet').value = pending; addTorrent() }
  startPolling()
}
$('#loginForm').addEventListener('submit', async (e) => {
  e.preventDefault(); $('#loginErr').textContent = ''
  try { await api('/api/login', { method: 'POST', body: { password: $('#password').value } }); $('#password').value = ''; showMain() } catch (err) { $('#loginErr').textContent = err.message }
})

// ───────────── add torrents ─────────────
let pendingPlay = null
async function addTorrent (body) {
  $('#addErr').textContent = ''
  const btn = $('#addBtn'); btn.disabled = true; btn.textContent = 'Adding…'
  try {
    body = body || { magnet: $('#magnet').value.trim() }
    if (!body.magnet && !body.torrentBase64) throw new Error('Paste a magnet link first')
    body.full = $('#fullChk').checked
    const r = await api('/api/torrents', { method: 'POST', body })
    $('#magnet').value = ''
    pendingPlay = r.hash
    expanded.add(r.hash)
    toast(r.duplicate ? 'Already in your list — opening it' : 'Added! Finding peers…')
    refresh()
  } catch (err) { $('#addErr').textContent = err.message } finally { btn.disabled = false; btn.textContent = '▶ Stream now' }
}
$('#addBtn').onclick = () => addTorrent()
$('#magnet').addEventListener('keydown', (e) => { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); addTorrent() } })
$('#pasteBtn').onclick = async () => {
  try {
    const t = (await navigator.clipboard.readText()).trim()
    if (!t) return toast('Clipboard is empty')
    $('#magnet').value = t
    if (/^magnet:\?/i.test(t)) addTorrent()
  } catch { toast('Long-press the box and choose Paste') ; $('#magnet').focus() }
}
$('#torrentFile').onchange = (e) => {
  const f = e.target.files[0]; if (!f) return
  const rd = new FileReader()
  rd.onload = () => addTorrent({ torrentBase64: String(rd.result).split(',')[1] })
  rd.readAsDataURL(f)
  e.target.value = ''
}

// ───────────── list ─────────────
let data = { torrents: [], stats: {} }
const expanded = new Set(JSON.parse(localStorage.getItem('expanded') || '[]'))
const saveExpanded = () => localStorage.setItem('expanded', JSON.stringify([...expanded]))
let pollTimer = null
function startPolling () { stopPolling(); refresh(); pollTimer = setInterval(() => { if (!document.hidden) refresh() }, 2000) }
function stopPolling () { clearInterval(pollTimer); pollTimer = null }

async function refresh () {
  try { data = await api('/api/torrents') } catch { return }
  render()
  updatePlayerStats()
  if (pendingPlay) {
    const t = data.torrents.find(x => x.hash === pendingPlay)
    if (t?.ready) {
      pendingPlay = null
      const v = bestVideo(t)
      if (v) openPlayer(t.hash, v.idx)
    }
  }
}

function bestVideo (t) {
  const vids = t.files.filter(f => f.kind === 'video')
  if (!vids.length) return null
  return vids.reduce((a, b) => (b.length > a.length ? b : a))
}

function fileActions (t, f) {
  const abs = location.origin + f.url
  const play = ['video', 'audio', 'sample'].includes(f.kind)
  let h = ''
  if (play) h += `<button class="btn sm primary" data-act="play" data-hash="${t.hash}" data-idx="${f.idx}">▶ Play</button>`
  if (play && isAndroid) h += `<a class="btn sm" href="${esc(intentUrl(abs, f.name, 'org.videolan.vlc'))}">VLC</a>`
  if (play && isIOS) h += `<a class="btn sm" href="${esc('vlc-x-callback://x-callback-url/stream?url=' + encodeURIComponent(abs))}">VLC</a>`
  h += `<button class="btn sm" data-act="copy" data-url="${esc(abs)}">🔗 Link</button>`
  h += `<a class="btn sm" href="${esc(f.url)}?dl=1">⬇ Download</a>`
  if (play && !t.full && f.progress < 1) h += `<button class="btn sm ${f.picked ? 'on' : ''}" data-act="pick" data-hash="${t.hash}" data-idx="${f.idx}" data-pick="${f.picked ? 0 : 1}">${f.picked ? '☁ Saving to server' : '☁ Save to server'}</button>`
  return h
}

function renderFiles (t) {
  if (!t.ready) return `<div class="file muted small">${t.error ? '⚠ ' + esc(t.error) : 'Fetching torrent info from peers… (usually a few seconds)'}</div>`
  const order = { video: 0, audio: 1, sample: 2, subtitle: 3, image: 4, other: 5 }
  const files = [...t.files].sort((a, b) => (order[a.kind] - order[b.kind]) || a.path.localeCompare(b.path, undefined, { numeric: true }))
  const shown = files.slice(0, 300)
  return shown.map(f => `
    <div class="file">
      <div class="file-name"><span class="badge ${f.kind}">${esc(f.ext || f.kind)}</span>${esc(f.name)}</div>
      <div class="file-meta">${fmtBytes(f.length)} · ${(f.progress * 100).toFixed(f.progress > 0 && f.progress < 0.01 ? 1 : 0)}% on server</div>
      <div class="file-actions">${fileActions(t, f)}</div>
    </div>`).join('') + (files.length > shown.length ? `<div class="file muted small">…and ${files.length - shown.length} more files</div>` : '')
}

function render () {
  const list = $('#list')
  const { torrents, stats } = data
  $('#empty').classList.toggle('hidden', torrents.length > 0)
  $('#speed').textContent = `↓ ${fmtSpeed(stats.down || 0)} · ↑ ${fmtSpeed(stats.up || 0)}`
  if (stats.disk?.total) $('#disk').textContent = `Server disk: ${fmtBytes(stats.disk.free)} free of ${fmtBytes(stats.disk.total)} · unused torrents auto-delete after ${stats.keepHours}h`

  const seen = new Set()
  torrents.forEach((t, i) => {
    seen.add(t.hash)
    let card = list.querySelector(`[data-card="${t.hash}"]`)
    if (!card) {
      card = document.createElement('div'); card.className = 'card'; card.dataset.card = t.hash
      card.innerHTML = `
        <div class="card-head" data-act="toggle" data-hash="${t.hash}">
          <div class="card-title"></div>
          <div class="meta"></div>
          <div class="bar"><i></i></div>
        </div>
        <div class="card-actions"></div>
        <div class="files hidden"></div>`
    }
    if (list.children[i] !== card) list.insertBefore(card, list.children[i] || null)
    $('.card-title', card).textContent = t.name
    const pct = (t.progress * 100)
    const parts = []
    if (t.ready) parts.push(`${fmtBytes(t.length)}`)
    parts.push(`${t.peers} peers`)
    if (t.downloadSpeed > 1024) parts.push(`↓ ${fmtSpeed(t.downloadSpeed)}`)
    if (t.uploadSpeed > 1024) parts.push(`↑ ${fmtSpeed(t.uploadSpeed)}`)
    if (t.ready) parts.push(t.done ? '✓ fully on server' : `${pct.toFixed(pct < 1 && pct > 0 ? 1 : 0)}% on server`)
    if (t.streams) parts.push('<span class="pill">● streaming</span>')
    else if (t.expiresAt) parts.push(`auto-delete in ${fmtLeft(t.expiresAt - Date.now())}`)
    $('.meta', card).innerHTML = parts.join(' · ')
    const bar = $('.bar', card); bar.classList.toggle('done', t.done); $('i', bar).style.width = `${pct}%`

    const v = t.ready && bestVideo(t)
    const actSig = `${t.ready}|${t.full}|${!!v}|${t.done}`
    const actions = $('.card-actions', card)
    if (actions.dataset.sig !== actSig) {
      actions.dataset.sig = actSig
      actions.innerHTML = `
        ${v ? `<button class="btn sm primary" data-act="play" data-hash="${t.hash}" data-idx="${v.idx}">▶ Play</button>` : ''}
        ${t.ready && !t.done ? `<button class="btn sm ${t.full ? 'on' : ''}" data-act="full" data-hash="${t.hash}" data-full="${t.full ? 0 : 1}">${t.full ? '☁ Downloading all' : '☁ Download all'}</button>` : ''}
        ${t.ready && t.files.filter(f => f.kind === 'video').length > 1 ? `<button class="btn sm" data-act="copy" data-url="${esc(location.origin + t.playlist)}">📃 Playlist link</button>` : ''}
        <button class="btn sm" data-act="files" data-hash="${t.hash}">${expanded.has(t.hash) ? '▴ Files' : '▾ Files'}</button>
        <button class="btn sm danger" data-act="delete" data-hash="${t.hash}">🗑</button>`
    } else {
      const fb = actions.querySelector('[data-act="files"]'); if (fb) fb.textContent = expanded.has(t.hash) ? '▴ Files' : '▾ Files'
    }

    const filesEl = $('.files', card)
    const open = expanded.has(t.hash)
    filesEl.classList.toggle('hidden', !open)
    if (open) {
      const sig = `${t.ready}|${t.full}|${t.error}|` + t.files.map(f => `${f.picked ? 1 : 0}${Math.floor(f.progress * 100)}`).join(',')
      if (filesEl.dataset.sig !== sig) { filesEl.dataset.sig = sig; filesEl.innerHTML = renderFiles(t) }
    }
  })
  for (const card of [...list.children]) if (!seen.has(card.dataset.card)) card.remove()
}

document.addEventListener('click', async (e) => {
  const el = e.target.closest('[data-act]'); if (!el) return
  const { act, hash, idx } = el.dataset
  try {
    if (act === 'toggle' || act === 'files') {
      expanded.has(hash) ? expanded.delete(hash) : expanded.add(hash); saveExpanded(); render()
    } else if (act === 'play') {
      openPlayer(hash, Number(idx))
    } else if (act === 'copy') {
      copy(el.dataset.url)
    } else if (act === 'pick') {
      await api(`/api/torrents/${hash}/files/${idx}/pick`, { method: 'POST', body: { pick: el.dataset.pick === '1' } }); refresh()
    } else if (act === 'full') {
      await api(`/api/torrents/${hash}/full`, { method: 'POST', body: { full: el.dataset.full === '1' } }); refresh()
      toast(el.dataset.full === '1' ? 'Downloading the whole torrent to your server' : 'Back to stream-only')
    } else if (act === 'delete') {
      if (!confirm('Remove this torrent and delete its files from the server?')) return
      await api(`/api/torrents/${hash}`, { method: 'DELETE' }); expanded.delete(hash); saveExpanded(); refresh()
    }
  } catch (err) { toast(err.message) }
})

// ───────────── external players ─────────────
function intentUrl (absUrl, title, pkg) {
  const u = new URL(absUrl)
  return `intent://${u.host}${u.pathname}${u.search}#Intent;scheme=${u.protocol.replace(':', '')};type=video/*;${pkg ? `package=${pkg};` : ''}S.title=${encodeURIComponent(title)};end`
}
function extPlayerButtons (absUrl, title) {
  const b = []
  if (isAndroid) {
    b.push(['VLC', intentUrl(absUrl, title, 'org.videolan.vlc')])
    b.push(['MX Player', intentUrl(absUrl, title, 'com.mxtech.videoplayer.ad')])
    b.push(['Just Player', intentUrl(absUrl, title, 'com.brouken.player')])
    b.push(['Other app…', intentUrl(absUrl, title, '')])
  } else if (isIOS) {
    b.push(['VLC', 'vlc-x-callback://x-callback-url/stream?url=' + encodeURIComponent(absUrl)])
    b.push(['Infuse', 'infuse://x-callback-url/play?url=' + encodeURIComponent(absUrl)])
    b.push(['Outplayer', 'outplayer://' + absUrl])
  } else {
    b.push(['Open in VLC', 'vlc://' + absUrl])
  }
  return b.map(([n, h]) => `<a class="btn sm" href="${esc(h)}">${esc(n)}</a>`).join('') +
    `<button class="btn sm" data-act="copy" data-url="${esc(absUrl)}">🔗 Copy link</button>`
}

// ───────────── player ─────────────
const video = $('#video')
const P = { hash: null, idx: null, mode: 'direct', probe: null, offset: 0, audio: null, checkTimer: null }

function curTorrent () { return data.torrents.find(t => t.hash === P.hash) }

function openPlayer (hash, idx) {
  const t = data.torrents.find(x => x.hash === hash); if (!t) return
  const f = t.files.find(x => x.idx === idx); if (!f) return
  Object.assign(P, { hash, idx, mode: 'direct', probe: null, offset: 0, audio: null, autoTried: false })
  $('#player').classList.remove('hidden')
  document.body.style.overflow = 'hidden'
  $('#playerTitle').textContent = f.name
  $('#extPlayers').innerHTML = extPlayerButtons(location.origin + f.url, f.name)
  $('#playerMsg').classList.add('hidden')
  $('#audioSelect').classList.add('hidden')
  $('#compatBtn').classList.toggle('hidden', !data.stats.ffmpeg)
  $('#directBtn').classList.add('hidden')
  setupSubtitles(t, f)
  playDirect()
  history.pushState({ player: 1 }, '')
}

let subs = []
function setupSubtitles (t, f) {
  const base = f.name.replace(/\.[^.]+$/, '').toLowerCase()
  subs = t.files.filter(x => x.kind === 'subtitle' && ['srt', 'vtt'].includes(x.ext))
    .sort((a, b) => (b.name.toLowerCase().includes(base) - a.name.toLowerCase().includes(base)) || /eng|english/i.test(b.name) - /eng|english/i.test(a.name))
  const sel = $('#subSelect')
  if (!subs.length) { sel.classList.add('hidden'); loadTracks(0); return }
  sel.innerHTML = '<option value="-1">Subtitles: off</option>' + subs.map((s, i) => `<option value="${i}">${esc(s.name)}</option>`).join('')
  sel.value = '-1'
  sel.classList.remove('hidden')
  sel.onchange = applySubChoice
  loadTracks(0)
}
function loadTracks (shift) {
  [...video.querySelectorAll('track')].forEach(tr => tr.remove())
  subs.forEach((s) => {
    const tr = document.createElement('track')
    tr.kind = 'subtitles'; tr.label = s.name; tr.srclang = 'und'
    tr.src = s.url.replace(/^\/f\//, '/sub/').replace(/\/[^/]+$/, '/sub.vtt') + (shift ? `?shift=${Math.floor(shift)}` : '')
    video.appendChild(tr)
  })
  setTimeout(applySubChoice, 50)
}
function applySubChoice () {
  const v = $('#subSelect').value
  ;[...video.textTracks].forEach((tt, i) => { tt.mode = String(i) === v ? 'showing' : 'disabled' })
}

function showMsg (html) { const m = $('#playerMsg'); m.innerHTML = html; m.classList.remove('hidden') }

function playDirect () {
  const t = curTorrent(); const f = t.files.find(x => x.idx === P.idx)
  if (P.mode !== 'direct' || P.offset) loadTracks(0)
  P.mode = 'direct'; P.offset = 0
  $('#tcBar').classList.add('hidden')
  $('#directBtn').classList.add('hidden')
  $('#compatBtn').classList.toggle('hidden', !data.stats.ffmpeg)
  video.controls = true
  // Chrome can usually play MKV (H.264/AAC/Opus) when told it's WebM
  video.src = f.url + (f.ext === 'mkv' ? '?mkvAsWebm=1' : '')
  video.play().catch(() => {})
  setBuffering(true)
  clearTimeout(P.checkTimer)
  // after a while, detect "video plays but no picture/sound" (unsupported codecs)
  P.checkTimer = setTimeout(checkCodecs, 9000)
}

function checkCodecs () {
  if (P.mode !== 'direct' || $('#player').classList.contains('hidden')) return
  if (video.readyState < 2 || video.currentTime < 1) return (P.checkTimer = setTimeout(checkCodecs, 4000))
  const noVideo = video.videoWidth === 0 && curTorrent()?.files.find(x => x.idx === P.idx)?.kind === 'video'
  const noAudio = ('webkitAudioDecodedByteCount' in video && video.webkitAudioDecodedByteCount === 0) || video.mozHasAudio === false
  if (noVideo || noAudio) suggestFallback(noVideo ? 'No picture?' : 'No sound?')
}

function suggestFallback (why) {
  showMsg(`<b>${why}</b> Your browser can’t decode this file’s ${why === 'No sound?' ? 'audio (often AC3/DTS)' : 'format'}. ` +
    (data.stats.ffmpeg ? 'Tap <b>🛠 Compatibility mode</b> to convert it on the server, or use an external player below.' : 'Use an external player below (VLC plays everything).'))
}

video.addEventListener('error', () => {
  if ($('#player').classList.contains('hidden') || !video.getAttribute('src')) return
  setBuffering(false)
  if (P.mode === 'direct') {
    if (data.stats.ffmpeg && !P.autoTried) { P.autoTried = true; showMsg('This format doesn’t play natively in your browser — switching to <b>Compatibility mode</b>…'); return playCompat() }
    suggestFallback('Can’t play this format here.')
  } else {
    showMsg('Compatibility mode failed for this file. Please use an external player below — VLC plays everything.')
  }
})
video.addEventListener('waiting', () => setBuffering(true))
video.addEventListener('playing', () => setBuffering(false))
video.addEventListener('canplay', () => setBuffering(false))
video.addEventListener('timeupdate', () => {
  if (P.mode === 'compat') {
    const t = P.offset + video.currentTime
    $('#tcTime').textContent = fmtTime(t)
    if (!seeking) $('#tcSeek').value = Math.floor(t)
  }
})

function setBuffering (on) {
  $('#buffering').classList.toggle('hidden', !on)
  updatePlayerStats()
}
function updatePlayerStats () {
  if ($('#player').classList.contains('hidden')) return
  const t = curTorrent(); if (!t) return
  const f = t.files.find(x => x.idx === P.idx)
  const txt = `${t.peers} peers · ↓ ${fmtSpeed(t.downloadSpeed)} · this file ${(f ? f.progress * 100 : 0).toFixed(0)}% on server`
  $('#playerStats').textContent = txt
  $('#bufText').textContent = t.peers ? `Buffering… ${t.peers} peers · ${fmtSpeed(t.downloadSpeed)}` : 'Connecting to peers…'
}

async function playCompat (start = 0) {
  const t = curTorrent(); const f = t.files.find(x => x.idx === P.idx)
  P.mode = 'compat'
  $('#compatBtn').classList.add('hidden'); $('#directBtn').classList.remove('hidden')
  setBuffering(true); $('#bufText').textContent = 'Preparing compatibility mode…'
  if (!P.probe) {
    try { P.probe = await api(`/api/probe/${t.hash}/${f.idx}`) } catch { P.probe = {} }
    const auds = P.probe.audios || []
    if (auds.length > 1) {
      const sel = $('#audioSelect')
      sel.innerHTML = auds.map(a => `<option value="${a.index}">Audio: ${esc([a.lang, a.title, a.codec].filter(Boolean).join(' · ') || ('#' + a.index))}</option>`).join('')
      sel.classList.remove('hidden')
      sel.onchange = () => { P.audio = sel.value; playCompat(P.offset + video.currentTime) }
    }
  }
  const vc = P.probe.video?.codec
  let v = 'x264'
  const pix = P.probe.video?.pix || 'yuv420p'
  if (vc === 'h264' && pix === 'yuv420p') v = 'copy'
  else if (vc === 'hevc' && (video.canPlayType('video/mp4; codecs="hvc1.1.6.L93.B0"') || (window.MediaSource && MediaSource.isTypeSupported?.('video/mp4; codecs="hvc1.1.6.L93.B0"')))) v = 'hevc'
  const dur = P.probe.duration || 0
  $('#tcBar').classList.toggle('hidden', !dur)
  $('#tcSeek').max = Math.floor(dur); $('#tcDur').textContent = fmtTime(dur)
  P.offset = Math.floor(start)
  loadTracks(P.offset)
  const q = new URLSearchParams({ start: Math.floor(start), v })
  if (P.audio != null) q.set('a', P.audio)
  video.src = f.url.replace(/^\/f\//, '/tc/').replace(/\/[^/]+$/, '/video.mp4') + '?' + q
  video.play().catch(() => {})
  if (v === 'x264') showMsg('Compatibility mode: converting this video on your server. Use the slider below to jump around. If it stutters, an external player (VLC) will be smoother.')
}

let seeking = false
$('#tcSeek').addEventListener('input', () => { seeking = true; $('#tcTime').textContent = fmtTime($('#tcSeek').value) })
$('#tcSeek').addEventListener('change', () => { seeking = false; playCompat(Number($('#tcSeek').value)) })
$('#compatBtn').onclick = () => playCompat(0)
$('#directBtn').onclick = () => { $('#playerMsg').classList.add('hidden'); playDirect() }

function closePlayer (fromPop) {
  clearTimeout(P.checkTimer)
  video.pause(); video.removeAttribute('src'); video.load()
  ;[...video.querySelectorAll('track')].forEach(tr => tr.remove())
  $('#player').classList.add('hidden'); document.body.style.overflow = ''
  P.hash = null; P.autoTried = false
  if (!fromPop && history.state?.player) history.back()
}
$('#closePlayer').onclick = () => closePlayer()
window.addEventListener('popstate', () => { if (!$('#player').classList.contains('hidden')) closePlayer(true) })

// ───────────── menu / PWA ─────────────
$('#menuBtn').onclick = () => $('#menu').classList.remove('hidden')
$('#menu').addEventListener('click', (e) => { if (e.target.id === 'menu' || e.target.hasAttribute('data-close')) $('#menu').classList.add('hidden') })
$('#logoutBtn').onclick = async () => { await api('/api/logout', { method: 'POST' }).catch(() => {}); $('#menu').classList.add('hidden'); showLogin() }
$('#passBtn').onclick = async () => {
  const current = prompt('Current password:'); if (current == null) return
  const next = prompt('New password (min 6 characters):'); if (next == null) return
  try { await api('/api/password', { method: 'POST', body: { current, next } }); toast('Password changed. Old links stopped working.'); refresh() } catch (err) { toast(err.message) }
}
$('#magnetHandlerBtn').onclick = () => {
  try {
    navigator.registerProtocolHandler('magnet', `${location.origin}/?magnet=%s`)
    toast('Done! Confirm the prompt if your browser asks.')
  } catch (err) { toast('Your browser doesn’t support this (iPhone Safari doesn’t). Use copy & paste instead.') }
}
let installEvt = null
window.addEventListener('beforeinstallprompt', (e) => { e.preventDefault(); installEvt = e; $('#installBtn').classList.remove('hidden') })
$('#installBtn').onclick = async () => { if (!installEvt) return; installEvt.prompt(); installEvt = null; $('#installBtn').classList.add('hidden') }
$('#installHint').textContent = isIOS
  ? 'iPhone: tap the Share button, then “Add to Home Screen” to get a 4K app icon.'
  : 'Tip: install 4K as an app — then you can “Share” magnet links straight to it.'
if ('serviceWorker' in navigator) navigator.serviceWorker.register('/sw.js').catch(() => {})

// ───────────── boot ─────────────
api('/api/me').then(r => r.authed ? showMain() : showLogin()).catch(showLogin)
