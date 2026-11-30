import { store } from './store.js';
import { SOURCES, getSource } from './sources.js';
import { Player } from './player.js';

const $ = (s) => document.querySelector(s);
const $$ = (s) => document.querySelectorAll(s);

const screens = { list: $('#screen-list'), detail: $('#screen-detail'), player: $('#screen-player') };
let currentSourceId = store.get('source') || 'demo';
let player = null;
let detailCache = {};

/* ---------------- navigation ---------------- */
function show(name) {
  Object.entries(screens).forEach(([k, el]) => el.hidden = (k !== name));
  const onPlayer = name === 'player';
  $('#topbar').style.display = onPlayer ? 'none' : 'flex';
  $('#searchbar').style.display = onPlayer ? 'none' : 'flex';
  $('#source-chips').style.display = onPlayer ? 'none' : 'flex';
  $('#btn-back').hidden = (name === 'list');
}

function back() {
  if (!screens.player.hidden) { closePlayer(); show('list'); }
  else if (!screens.detail.hidden) show('list');
}

/* ---------------- source chips ---------------- */
function renderChips() {
  const wrap = $('#source-chips');
  wrap.innerHTML = '';
  SOURCES.forEach(s => {
    const c = document.createElement('div');
    c.className = 'chip' + (s.id === currentSourceId ? ' active' : '');
    c.textContent = s.name;
    c.onclick = () => {
      currentSourceId = s.id; store.set('source', s.id);
      renderChips(); $('#search-input').value = '';
      runSearch('');
    };
    wrap.appendChild(c);
  });
}

/* ---------------- search + results ---------------- */
async function runSearch(q) {
  const src = getSource(currentSourceId);
  const grid = $('#section-results');
  $('#section-empty').style.display = q ? 'none' : 'block';
  if (!q) { grid.innerHTML = ''; return; }
  grid.innerHTML = '<div class="skeleton" style="height:240px"></div>'.repeat(6);
  try {
    const results = await src.search(q);
    grid.innerHTML = '';
    if (!results.length) {
      grid.innerHTML = `<p style="color:var(--muted);grid-column:1/-1">No results${src.type==='scrape'?' for this source (enable the proxy in ⚙ to scrape 4KHDhub)':''}. Try “Paste link”.</p>`;
      return;
    }
    results.forEach(r => grid.appendChild(card(r, src)));
  } catch (e) {
    grid.innerHTML = `<p style="color:var(--danger);grid-column:1/-1">${e.message || e}</p>`;
  }
}

function card(r, src) {
  const d = document.createElement('div');
  d.className = 'card';
  d.innerHTML = `
    ${r.poster ? `<img loading="lazy" src="${r.poster}" onerror="this.style.visibility='hidden'">` : ''}
    <div class="meta"><div class="t">${esc(r.title)}</div>
    <div class="s">${r.year || ''}${r.kind ? ' · ' + r.kind : ''}</div></div>`;
  d.onclick = () => openDetail(r, src);
  return d;
}

/* ---------------- detail ---------------- */
async function openDetail(r, src) {
  const id = r.id;
  $('#detail-title').textContent = r.title;
  $('#detail-poster').src = r.poster || '';
  $('#detail-desc').textContent = r.desc || '';
  $('#detail-episodes').innerHTML = '<div class="skeleton" style="height:120px"></div>';
  $('#detail-actions').innerHTML = '';
  show('detail');

  let data;
  try { data = detailCache[id] || await src.details(id); detailCache[id] = data; }
  catch (e) { $('#detail-episodes').innerHTML = `<p style="color:var(--danger)">${e.message||e}</p>`; return; }

  $('#detail-title').textContent = data.title || r.title;
  $('#detail-poster').src = data.poster || r.poster || '';
  $('#detail-desc').textContent = data.desc || '';

  // watchlist toggle
  const wl = document.createElement('button');
  wl.className = 'ghost-btn';
  const refresh = () => wl.textContent = store.inWatch(id) ? '★ In Watchlist' : '☆ Watchlist';
  refresh();
  wl.onclick = () => { store.toggleWatch({ id, title: data.title, poster: data.poster, source: src.id }); refresh(); };
  $('#detail-actions').appendChild(wl);

  const eps = $('#detail-episodes');
  eps.innerHTML = '';
  (data.seasons || []).forEach((season, si) => {
    if (data.seasons.length > 1) {
      const h = document.createElement('div'); h.className = 'season-head'; h.textContent = season.name; eps.appendChild(h);
    }
    const g = document.createElement('div'); g.className = 'ep-grid';
    (season.episodes || []).forEach(ep => {
      const b = document.createElement('div'); b.className = 'ep'; b.textContent = ep.title.replace(/.*?(\d+).*/, '$1') || ep.title;
      if (/S\d+E\d+/i.test(ep.title) || /Ep\s*\d+/i.test(ep.title)) b.textContent = ep.title.match(/\d+/)?.[0] || ep.title;
      b.onclick = () => playEpisode(src, ep, data);
      g.appendChild(b);
    });
    eps.appendChild(g);
  });
  store.addRecent({ id, title: data.title, poster: data.poster, source: src.id });
}

/* ---------------- play ---------------- */
async function playEpisode(src, ep, data) {
  let stream;
  try { stream = await src.stream(ep.id); }
  catch (e) { alert('Could not get a playable link:\n' + (e.message || e)); return; }
  if (!stream || !stream.url) { alert('No stream returned for this episode.'); return; }
  openPlayer({ ...stream, title: data.title || ep.title, mediaId: ep.id });
}

function openPlayer({ url, title, headers, subtitles, mediaId }) {
  if (!player) player = new Player();
  show('player');
  player.load({ url, title, headers: headers || {}, subtitles: subtitles || [], mediaId });
}

function closePlayer() {
  if (player) player.destroy();
  show('list');
}

/* ---------------- settings sheet ---------------- */
function initSettings() {
  // move the sheet to app level so it works on any screen
  $('#app').appendChild($('#settings-sheet'));
  const speed = $('#set-speed'), buffer = $('#set-buffer'), proxy = $('#set-proxy');
  speed.value = store.get('speed') || 1;
  buffer.value = store.get('buffer') || 'balanced';
  proxy.value = store.get('proxy') || '';
  $('#btn-settings').onclick = () => { $('#settings-sheet').hidden = !$('#settings-sheet').hidden; };
  $('#set-save').onclick = () => {
    store.set('speed', parseFloat(speed.value) || 1);
    store.set('buffer', buffer.value);
    store.set('proxy', proxy.value.trim());
    if (player) { player._applySpeed(store.get('speed')); }
    $('#settings-sheet').hidden = true;
    toast('Saved');
  };
}

/* ---------------- misc ---------------- */
function esc(s){return String(s||'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));}
let tt;
function toast(m){const el=$('#toast');el.textContent=m;el.hidden=false;clearTimeout(tt);tt=setTimeout(()=>el.hidden=true,2400);}

/* ---------------- boot ---------------- */
function boot() {
  $('#btn-back').onclick = back;
  $('#btn-search').onclick = () => runSearch($('#search-input').value.trim());
  $('#search-input').addEventListener('keydown', e => { if (e.key === 'Enter') runSearch(e.target.value.trim()); });
  $('#btn-demo').onclick = () => { currentSourceId='demo'; store.set('source','demo'); renderChips(); runSearch('');
    getSource('demo').details('demo-bbb').then(d=>playEpisode(getSource('demo'), {id:'demo-bbb',title:d.title}, d)); };
  window.addEventListener('player:close', closePlayer);
  renderChips();
  initSettings();
  show('list');
  runSearch(''); // show demo selection on first load
  if ('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js').catch(()=>{});
}
boot();
