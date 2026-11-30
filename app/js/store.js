// Persistent client-side storage: settings, resume points, watchlist, recents, subtitle style.
const KEY = 'streamfix.v1';

const defaultSub = {
  font: 'sans-serif',
  size: 28,            // px (Cloudstream default ~25sp)
  text: '#ffffff',
  outline: '#000000',
  bg: '#00000000',     // per-line background box (transparent = off)
  window: '#00000000', // wider window box (transparent = off)
  edge: 'outline',     // none | outline | shadow | raised | depressed
  elevation: 12,       // % from bottom
  offset: 0,           // ms sync
  bold: false,
  italic: false,
  align: 'bottom-center',
};

const defaults = {
  speed: 1,
  buffer: 'balanced',      // low | balanced | high
  proxy: '',               // optional proxy base URL
  source: 'demo',
  sub: { ...defaultSub },
  resume: {},
  watchlist: [],
  recents: [],
};

function load() {
  try {
    const raw = localStorage.getItem(KEY);
    if (!raw) return { ...defaults };
    const s = JSON.parse(raw);
    return { ...defaults, ...s, sub: { ...defaultSub, ...(s.sub || {}) } };
  } catch { return { ...defaults }; }
}

let state = load();
function persist() { try { localStorage.setItem(KEY, JSON.stringify(state)); } catch {} }

export const store = {
  get: (k) => state[k],
  set: (k, v) => { state[k] = v; persist(); },
  all: () => state,
  sub: () => state.sub,
  setSub: (patch) => { state.sub = { ...state.sub, ...patch }; persist(); },
  resetSub: () => { state.sub = { ...defaultSub }; persist(); },

  setResume(id, t, d) {
    state.resume[id] = { t: Math.floor(t), d: Math.floor(d), at: Date.now() };
    persist();
  },
  getResume(id) { return state.resume[id] || null; },

  addRecent(item) {
    state.recents = [item, ...state.recents.filter(r => r.id !== item.id)].slice(0, 30);
    persist();
  },
  toggleWatch(item) {
    const i = state.watchlist.findIndex(w => w.id === item.id);
    if (i >= 0) state.watchlist.splice(i, 1); else state.watchlist.unshift(item);
    persist();
    return i < 0;
  },
  inWatch(id) { return state.watchlist.some(w => w.id === id); },
};
