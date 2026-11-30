// Build a single self-contained streamfix.html (CSS + hls.js + JS inlined).
// Usage: node build-standalone.js   ->  dist/streamfix.html
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.join(path.dirname(fileURLToPath(import.meta.url)), 'app');
const out = path.join(path.dirname(fileURLToPath(import.meta.url)), 'dist');
fs.mkdirSync(out, { recursive: true });

const read = (p) => fs.readFileSync(path.join(root, p), 'utf8');

// strip ES module import/export so the files can be concatenated into one classic script
const strip = (code) => code
  .split('\n')
  .filter(l => !/^\s*import\s/.test(l))
  .map(l => l.replace(/^\s*export\s+default\s+/, '').replace(/^\s*export\s+/, ''))
  .join('\n');

const css = read('css/style.css');
const hls = read('lib/hls.min.js');
const js = ['js/store.js', 'js/sources.js', 'js/player.js', 'js/app.js']
  .map(f => '\n/* ===== ' + f + ' ===== */\n' + strip(read(f))).join('\n');

const manifest = JSON.parse(read('manifest.webmanifest'));
const manifestUri = 'data:application/manifest+json,' + encodeURIComponent(JSON.stringify(manifest));

let html = read('index.html');
html = html.replace('<link rel="stylesheet" href="css/style.css" />', `<style>\n${css}\n</style>`);
html = html.replace('<link rel="manifest" href="manifest.webmanifest" />', `<link rel="manifest" href="${manifestUri}" />`);
html = html.replace('<script src="lib/hls.min.js"></script>', `<script>${hls}</script>`);
html = html.replace('<script type="module" src="js/app.js"></script>', `<script>${js}</script>`);

fs.writeFileSync(path.join(out, 'streamfix.html'), html);
console.log('Wrote dist/streamfix.html (' + (html.length/1024).toFixed(0) + ' KB)');
