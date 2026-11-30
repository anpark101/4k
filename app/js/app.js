import { store } from './store.js';
import { SOURCES, getSource } from './sources.js';
import { Player } from './player.js';

const $ = (s) => document.querySelector(s);
const screens = { list: $('#screen-list'), detail: $('#screen-detail'), player: $('#screen-player') };
let currentSourceId = store.get('source') || 'demo';
let player = null;
let detailCache = {};

/* ---------------- navigation ---------------- */
function show(name){
  Object.entries(screens).forEach(([k,el])=> el.hidden = (k!==name));
  const onPlayer = name==='player';
  $('#topbar').style.display = onPlayer ? 'none':'flex';
  $('#searchbar').style.display = onPlayer ? 'none':'flex';
  $('#source-chips').style.display = onPlayer ? 'none':'flex';
  $('#btn-back').hidden = (name==='list');
}
function back(){ if(!screens.player.hidden){ closePlayer(); show('list'); } else if(!screens.detail.hidden) show('list'); }

/* ---------------- chips ---------------- */
function renderChips(){
  const wrap=$('#source-chips'); wrap.innerHTML='';
  SOURCES.forEach(s=>{
    const c=document.createElement('div'); c.className='chip'+(s.id===currentSourceId?' active':''); c.textContent=s.name;
    c.onclick=()=>{ currentSourceId=s.id; store.set('source',s.id); renderChips(); $('#search-input').value=''; runSearch(''); };
    wrap.appendChild(c);
  });
}

/* ---------------- search ---------------- */
async function runSearch(q){
  const src=getSource(currentSourceId);
  const grid=$('#section-results');
  $('#section-empty').style.display = q?'none':'block';
  if(!q){ grid.innerHTML=''; return; }
  grid.innerHTML='<div class="skeleton" style="height:240px"></div>'.repeat(6);
  try{
    const results=await src.search(q); grid.innerHTML='';
    if(!results.length){ grid.innerHTML=`<p style="color:var(--muted);grid-column:1/-1">No results${src.type==='scrape'?' for this source (enable the proxy in ⚙ to scrape 4KHDhub)':''}. Try “Paste link”.</p>`; return; }
    results.forEach(r=>grid.appendChild(card(r,src)));
  }catch(e){ grid.innerHTML=`<p style="color:var(--danger);grid-column:1/-1">${e.message||e}</p>`; }
}
function card(r,src){
  const d=document.createElement('div'); d.className='card';
  d.innerHTML=`${r.poster?`<img loading="lazy" src="${r.poster}" onerror="this.style.visibility='hidden'">`:''}
    <div class="meta"><div class="t">${esc(r.title)}</div><div class="s">${r.year||''}${r.kind?' · '+r.kind:''}</div></div>`;
  d.onclick=()=>openDetail(r,src); return d;
}

/* ---------------- detail ---------------- */
async function openDetail(r,src){
  $('#detail-title').textContent=r.title; $('#detail-poster').src=r.poster||''; $('#detail-desc').textContent=r.desc||'';
  $('#detail-episodes').innerHTML='<div class="skeleton" style="height:120px"></div>'; $('#detail-actions').innerHTML=''; show('detail');
  let data;
  try{ data=detailCache[r.id]||await src.details(r.id); detailCache[r.id]=data; }
  catch(e){ $('#detail-episodes').innerHTML=`<p style="color:var(--danger)">${e.message||e}</p>`; return; }
  $('#detail-title').textContent=data.title||r.title; $('#detail-poster').src=data.poster||r.poster||''; $('#detail-desc').textContent=data.desc||'';
  const wl=document.createElement('button'); wl.className='ghost-btn';
  const refresh=()=>wl.textContent=store.inWatch(r.id)?'★ In Watchlist':'☆ Watchlist'; refresh();
  wl.onclick=()=>{ store.toggleWatch({id:r.id,title:data.title,poster:data.poster,source:src.id}); refresh(); };
  $('#detail-actions').appendChild(wl);
  const eps=$('#detail-episodes'); eps.innerHTML='';
  (data.seasons||[]).forEach(season=>{
    if(data.seasons.length>1){ const h=document.createElement('div'); h.className='season-head'; h.textContent=season.name; eps.appendChild(h); }
    const g=document.createElement('div'); g.className='ep-grid';
    (season.episodes||[]).forEach(ep=>{ const b=document.createElement('div'); b.className='ep'; b.textContent=ep.title.match(/\d+/)?.[0]||ep.title; b.onclick=()=>playEpisode(src,ep,data); g.appendChild(b); });
    eps.appendChild(g);
  });
  store.addRecent({id:r.id,title:data.title,poster:data.poster,source:src.id});
}

/* ---------------- play ---------------- */
async function playEpisode(src,ep,data){
  let stream;
  try{ stream=await src.stream(ep.id); }catch(e){ alert('Could not get a playable link:\n'+(e.message||e)); return; }
  if(!stream||!stream.url){ alert('No stream returned for this episode.'); return; }
  openPlayer({...stream,title:data.title||ep.title,mediaId:ep.id});
}
function openPlayer({url,title,headers,subtitles,mediaId,mirrors,position,type}){
  if(!player) player=new Player();
  show('player');
  native('playerMode',true);
  player.subList=null; player.activeSub=null;
  player.load({url,title,headers:headers||{},subtitles:subtitles||[],mediaId,mirrors:mirrors||null,position:position||0,type:type||''});
}
/** Call into the Android app (no-op in a normal browser). */
function native(fn,...a){ try{ return window.StreamFixNative && window.StreamFixNative[fn] ? window.StreamFixNative[fn](...a) : undefined; }catch{ return undefined; } }
/** Payload from Cloudstream (via the StreamFix extension or any external-player intent). */
function handoff(obj){
  if(!obj||!obj.url) return false;
  openPlayer({url:obj.url,title:obj.title||'',headers:obj.headers||{},subtitles:obj.subtitles||[],mirrors:obj.mirrors||null,position:obj.position||0,mediaId:obj.mediaId||null,type:(obj.mirrors&&obj.mirrors[0]&&obj.mirrors[0].type)||''});
  return true;
}
window.StreamFixHandoff=(json)=>{ try{ handoff(typeof json==='string'?JSON.parse(json):json); }catch(e){ toast('Could not open link'); } };
/** Android back button. Returns true when handled inside the page. */
window.__sfBack=(external)=>{
  const open=[...document.querySelectorAll('.sheet:not([hidden]), #settings-sheet:not([hidden]), #subs-sheet:not([hidden]), #substyle-sheet:not([hidden])')];
  if(open.length){ open.forEach(e=>e.hidden=true); return true; }
  const inPlayer=!$('#screen-player').hidden;
  if(inPlayer){ if(external) return false; closePlayer(); return true; }
  if(!$('#screen-detail').hidden){ back(); return true; }
  return false;
};

/* ---------------- subtitle style sheet ---------------- */
function initSubStyle(){
  const ids=['ss-font','ss-size','ss-text','ss-outline','ss-bg','ss-window','ss-edge','ss-elev','ss-off','ss-bold','ss-italic'];
  const read=()=>({font:$('#ss-font').value,size:+$('#ss-size').value,text:$('#ss-text').value,outline:$('#ss-outline').value,bg:$('#ss-bg').value,window:$('#ss-window').value,edge:$('#ss-edge').value,elevation:+$('#ss-elev').value,offset:+$('#ss-off').value,bold:$('#ss-bold').checked,italic:$('#ss-italic').checked});
  const preview=()=>{ const s=read(); const edge={none:'',outline:`-webkit-text-stroke:2px ${s.outline};paint-order:stroke fill;text-shadow:0 0 1px ${s.outline};`,shadow:`text-shadow:0 2px 2px ${s.outline};`,raised:`text-shadow:-1px -1px 0 ${s.outline},1px 1px 0 rgba(255,255,255,.25);`,depressed:`text-shadow:1px 1px 0 ${s.outline},-1px -1px 0 rgba(255,255,255,.25);`}[s.edge];
    const pp=$('#sub-preview'); pp.style.cssText=`font-family:${s.font};font-size:${Math.min(s.size,40)}px;color:${s.text};${edge}`; if(s.bold)pp.style.fontWeight=700; if(s.italic)pp.style.fontStyle='italic'; };
  ids.forEach(id=>$(id).addEventListener('input',()=>{ $('#ss-size-v').textContent=$('#ss-size').value; $('#ss-elev-v').textContent=$('#ss-elev').value; $('#ss-off-v').textContent=$('#ss-off').value; preview(); }));
  $('#ss-align').querySelectorAll('button').forEach(b=>b.onclick=()=>{ $('#ss-align').querySelectorAll('button').forEach(x=>x.classList.remove('active')); b.classList.add('active'); });
  $('#ss-reset').onclick=()=>{ store.resetSub(); fillSubStyle(); preview(); };
  $('#ss-save').onclick=()=>{ store.setSub({...read(),align:$('#ss-align .active')?.dataset.a||'bottom-center'}); player?.applySubStyle(); $('#substyle-sheet').hidden=true; toast('Subtitle style saved'); };
  // open from subs sheet
  window.__openSubStyle=()=>{ fillSubStyle(); preview(); $('#subs-sheet').hidden=true; $('#substyle-sheet').hidden=false; };
  fillSubStyle(); preview();
}
function fillSubStyle(){
  const s=store.sub();
  $('#ss-font').value=s.font; $('#ss-size').value=s.size; $('#ss-size-v').textContent=s.size;
  $('#ss-text').value=s.text; $('#ss-outline').value=s.outline; $('#ss-bg').value=s.bg; $('#ss-window').value=s.window;
  $('#ss-edge').value=s.edge; $('#ss-elev').value=s.elevation; $('#ss-elev-v').textContent=s.elevation;
  $('#ss-off').value=s.offset; $('#ss-off-v').textContent=s.offset; $('#ss-bold').checked=!!s.bold; $('#ss-italic').checked=!!s.italic;
  $('#ss-align').querySelectorAll('button').forEach(b=>b.classList.toggle('active',b.dataset.a===s.align));
}

/* ---------------- subtitle / track picker ---------------- */
function initSubsSheet(){
  $('#p-subs').onclick=()=>{ buildSubsList(); $('#subs-sheet').hidden=false; };
  $('#subs-done').onclick=()=>{ $('#subs-sheet').hidden=true; };
  $('#subs-load').onclick=()=>{ const u=$('#subs-url').value.trim(); if(u) player?.setSubtitles(u); };
}
function buildSubsList(){
  const list=$('#subs-list'); list.innerHTML='';
  const head=t=>{ const h=document.createElement('div'); h.className='opt-head'; h.textContent=t; list.appendChild(h); };
  const opt=(label,active,fn)=>{ const b=document.createElement('button'); b.className='opt'+(active?' active':''); b.textContent=label; b.onclick=fn; list.appendChild(b); };
  head('Subtitles');
  opt('No Subtitles', !player?.activeSub, ()=>{ player?.clearSubtitles(); store.set('subsOff',true); buildSubsList(); });
  (player?.subList||[]).forEach(sb=>opt((sb.name||'Subtitle')+(sb.lang?` (${sb.lang})`:''), player.activeSub===sb.url, async ()=>{
    store.set('subsOff',false); if(sb.lang) store.set('subLang',sb.lang.slice(0,2));
    await player.setSubtitles(sb.url,sb.headers,sb.name); buildSubsList();
  }));
  opt('⚙ Subtitle style…', false, ()=>window.__openSubStyle && window.__openSubStyle());
  const mirrors=player?.mirrors||[];
  if(mirrors.length>1){
    head('Sources');
    mirrors.forEach((m,i)=>opt(`${m.name||'Source '+(i+1)}${m.quality>0?' · '+m.quality+'p':''}`, i===player.mirrorIdx, ()=>{ $('#subs-sheet').hidden=true; player.playMirror(i); }));
  }
}

/* ---------------- settings ---------------- */
function initSettings(){
  $('#app').appendChild($('#settings-sheet'));
  const speed=$('#set-speed'),buffer=$('#set-buffer'),proxy=$('#set-proxy');
  speed.value=store.get('speed')||1; buffer.value=store.get('buffer')||'balanced'; proxy.value=store.get('proxy')||'';
  $('#btn-settings').onclick=()=>{ $('#settings-sheet').hidden=!$('#settings-sheet').hidden; };
  $('#set-save').onclick=()=>{ store.set('speed',parseFloat(speed.value)||1); store.set('buffer',buffer.value); store.set('proxy',proxy.value.trim()); player&&player._applySpeed(store.get('speed')); $('#settings-sheet').hidden=true; toast('Saved'); };
}

/* ---------------- misc ---------------- */
function esc(s){return String(s||'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));}
let tt; function toast(m){const el=$('#toast');el.textContent=m;el.hidden=false;clearTimeout(tt);tt=setTimeout(()=>el.hidden=true,2400);}

/* ---------------- boot ---------------- */
function boot(){
  $('#btn-back').onclick=back;
  $('#btn-search').onclick=()=>runSearch($('#search-input').value.trim());
  $('#search-input').addEventListener('keydown',e=>{ if(e.key==='Enter') runSearch(e.target.value.trim()); });
  $('#btn-demo').onclick=()=>{ currentSourceId='demo'; store.set('source','demo'); renderChips(); runSearch(''); getSource('demo').details('demo-bbb').then(d=>playEpisode(getSource('demo'),{id:'demo-bbb',title:d.title},d)); };
  window.addEventListener('player:close',closePlayer);
  renderChips(); initSettings(); initSubStyle(); initSubsSheet();

  // "Add to Cloudstream" button (Android app only)
  if(window.StreamFixNative){
    const b=$('#btn-cs-ext');
    if(b){ b.hidden=false; b.onclick=()=>native('installExtension'); }
  }
  // Cloudstream / external handoff: #<encoded JSON {url,title,headers,mirrors,subtitles,position}>
  const h=location.hash.slice(1);
  if(h){
    try{
      const obj=JSON.parse(decodeURIComponent(h));
      if(handoff(obj)) return;
    }catch{}
  }
  show('list'); runSearch('');
  if('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js').catch(()=>{});
}
function closePlayer(){ if(player) player.destroy(); native('playerMode',false); show('list'); }
boot();
