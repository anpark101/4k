// Persistent client-side storage: settings, resume points, watchlist, recents.
const KEY = 'streamfix.v1';

const defaults = {
  speed: 1,
  buffer: 'balanced',      // low | balanced | high
  proxy: '',               // optional proxy base URL
  source: 'demo',          // last selected source
  resume: {},              // mediaId -> { t, d, at }
  watchlist: [],           // {id,title,poster,source}
  recents: [],             // {id,title,poster,source,ep}
};

function load() {
  try {
    const raw = localStorage.getItem(KEY);
    if (!raw) return { ...defaults };
    return { ...defaults, ...JSON.parse(raw) };
  } catch { return { ...defaults }; }
}

let state = load();

function persist() {
  try { localStorage.setItem(KEY, JSON.stringify(state)); } catch {}
}

export const store = {
  get: (k) => state[k],
  set: (k, v) => { state[k] = v; persist(); },
  all: () => state,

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
    if (i >= 0) state.watchlist.splice(i, 1);
    else state.watchlist.unshift(item);
    persist();
    return i < 0;
  },
  inWatch(id) { return state.watchlist.some(w => w.id === id); },
};
