// Dock web page. Vanilla JS, no libraries. Talks to the phone's JSON API.
'use strict';

const $ = id => document.getElementById(id);

/** Build an element: el('li', {class: 'x', onclick: f}, 'text', child, ...). Text is always set as text, never HTML. */
function el(tag, attrs, ...kids) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v == null || v === false) continue;
    if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
    else if (k === 'class') e.className = v;
    else if (v === true) e.setAttribute(k, '');
    else e.setAttribute(k, v);
  }
  for (const k of kids.flat(Infinity)) if (k != null) e.append(k instanceof Node ? k : String(k));
  return e;
}

function size(n) {
  if (n == null || n < 0) return '?';
  const u = ['B', 'KB', 'MB', 'GB', 'TB'];
  let i = 0;
  while (n >= 1024 && i < u.length - 1) { n /= 1024; i++; }
  return (i ? n.toFixed(n < 10 ? 1 : 0) : n) + ' ' + u[i];
}

function say(node, text, kind) {
  node.textContent = text || '';
  node.className = 'msg' + (kind ? ' ' + kind : '');
}

class Unauthorized extends Error {}

async function api(method, path, body) {
  const opt = { method, headers: { 'X-Dock': '1' }, credentials: 'same-origin', cache: 'no-store' };
  if (body !== undefined) { opt.headers['Content-Type'] = 'application/json'; opt.body = JSON.stringify(body); }
  let r;
  try { r = await fetch(path, opt); } catch (e) { throw new Error('Phone not reachable (is Dock still on?)'); }
  let j = {};
  try { j = await r.json(); } catch (e) { /* empty */ }
  if (r.status === 401 && path !== '/api/me') { showLogin(); throw new Unauthorized('Signed out'); }
  if (!r.ok) throw new Error(j.error || ('HTTP ' + r.status));
  return j;
}

// ---------------- sign-in and tabs ----------------

const loaders = {};
let current = 'music';

function showLogin() {
  $('tabs').hidden = true; $('logout').hidden = true;
  for (const s of document.querySelectorAll('main > section')) s.hidden = s.id !== 'login';
  $('code').focus();
}

function showApp() {
  $('login').hidden = true; $('tabs').hidden = false; $('logout').hidden = false;
  showTab(location.hash.slice(1) in loaders ? location.hash.slice(1) : current);
}

function showTab(name) {
  current = name;
  for (const b of document.querySelectorAll('#tabs button')) b.classList.toggle('on', b.dataset.tab === name);
  for (const s of document.querySelectorAll('main > section.tab')) s.hidden = s.id !== name;
  if (location.hash !== '#' + name) history.replaceState(null, '', '#' + name);
  loaders[name]();
}

for (const b of document.querySelectorAll('#tabs button')) b.addEventListener('click', () => showTab(b.dataset.tab));

$('loginForm').addEventListener('submit', async e => {
  e.preventDefault();
  const code = $('code').value.replace(/\D/g, '');
  try {
    await api('POST', '/api/login', { code });
    $('code').value = '';
    say($('loginMsg'), '');
    showApp();
  } catch (err) { say($('loginMsg'), err.message, 'err'); }
});

$('logout').addEventListener('click', async () => {
  try { await api('POST', '/api/logout'); } catch (e) { /* ignore */ }
  showLogin();
});

async function boot() {
  try {
    const me = await api('GET', '/api/me');
    if (me.auth) showApp(); else { showLogin(); if (me.blocked) say($('loginMsg'), 'Too many wrong codes. Restart Dock on the phone.', 'err'); }
  } catch (e) { showLogin(); say($('loginMsg'), e.message, 'err'); }
}

// ---------------- Music ----------------

const AUDIO = ['mp3', 'm4a', 'm4b', 'aac', 'ogg', 'oga', 'opus', 'flac', 'wav'];
const ALLOWED = AUDIO.concat(['jpg', 'jpeg', 'png']);
const ext = n => (n.lastIndexOf('.') > 0 ? n.slice(n.lastIndexOf('.') + 1).toLowerCase() : '');
const cleanName = s => s.replace(/[\u0000-\u001f\u007f\\:*?"<>|/]/g, '_').trim().replace(/^\.+/, '_');
let music = null;

loaders.music = loadMusic;
$('reloadMusic').addEventListener('click', loadMusic);
$('destRoot').addEventListener('change', fillFolders);

async function loadMusic() {
  try {
    music = await api('GET', '/api/music');
    say($('free'), size(music.free) + ' free of ' + size(music.total));
    fillFolders();
    drawTree();
  } catch (e) { if (!(e instanceof Unauthorized)) say($('free'), e.message, 'err'); }
}

function fillFolders() {
  const sel = $('destFolder'), keep = sel.value;
  sel.textContent = '';
  sel.append(el('option', { value: '' }, '(top level)'));
  const root = music && music.roots.find(r => r.name === $('destRoot').value);
  const walk = (d, depth) => {
    for (const s of d.dirs) {
      const rel = s.path.split('/').slice(1).join('/');
      sel.append(el('option', { value: rel }, '\u00a0\u00a0'.repeat(depth) + s.name));
      walk(s, depth + 1);
    }
  };
  if (root) walk(root, 0);
  if ([...sel.options].some(o => o.value === keep)) sel.value = keep;
}

function drawTree() {
  const box = $('tree');
  box.textContent = '';
  const ul = el('ul');
  for (const r of music.roots) ul.append(folderNode(r, true));
  box.append(el('div', { class: 'tree' }, ul));
}

const openFolders = new Set(['Music', 'Audiobooks']);

function folderNode(d, isRoot) {
  const meta = el('span', { class: 'meta' }, d.tracks + (d.tracks === 1 ? ' track' : ' tracks') + ' · ' + size(d.size));
  const acts = el('span', { class: 'acts' },
    el('button', { type: 'button', class: 'mini', title: 'New folder inside', onclick: ev => { ev.preventDefault(); newFolder(d.path); } }, '+ folder'),
    isRoot ? null : el('button', { type: 'button', class: 'mini', onclick: ev => { ev.preventDefault(); renameItem(d.path, d.name); } }, 'Rename'),
    isRoot ? null : el('button', { type: 'button', class: 'mini danger', onclick: ev => { ev.preventDefault(); deleteItem(d.path, true, d); } }, 'Delete'));
  const kids = el('ul');
  for (const s of d.dirs) kids.append(folderNode(s, false));
  for (const f of d.files) {
    const p = d.path + '/' + f.name;
    kids.append(el('li', { class: 'file' + (f.audio ? '' : ' other') },
      el('span', { class: 'line' }, f.name, el('span', { class: 'meta' }, size(f.size)),
        el('span', { class: 'acts' },
          el('button', { type: 'button', class: 'mini', onclick: () => renameItem(p, f.name) }, 'Rename'),
          el('button', { type: 'button', class: 'mini danger', onclick: () => deleteItem(p, false) }, 'Delete')))));
  }
  const det = el('details', { open: openFolders.has(d.path) },
    el('summary', {}, el('span', { class: 'line' }, el('strong', {}, d.name), meta, acts)), kids);
  det.addEventListener('toggle', () => { if (det.open) openFolders.add(d.path); else openFolders.delete(d.path); });
  return el('li', {}, det);
}

async function newFolder(parent) {
  const name = prompt('New folder in ' + parent + ':');
  if (!name) return;
  try { await api('POST', '/api/mkdir', { path: parent + '/' + cleanName(name) }); openFolders.add(parent); loadMusic(); }
  catch (e) { if (!(e instanceof Unauthorized)) alert(e.message); }
}

async function renameItem(path, old) {
  const name = prompt('Rename “' + old + '” to:', old);
  if (!name || name === old) return;
  try { await api('POST', '/api/rename', { path, name: cleanName(name) }); loadMusic(); }
  catch (e) { if (!(e instanceof Unauthorized)) alert(e.message); }
}

async function deleteItem(path, folder, d) {
  const what = folder ? 'the folder “' + path + '” with ' + d.tracks + ' tracks (' + size(d.size) + ')' : '“' + path + '”';
  if (!confirm('Delete ' + what + ' from the phone? This cannot be undone.')) return;
  try { await api('POST', '/api/delete', { path }); loadMusic(); }
  catch (e) { if (!(e instanceof Unauthorized)) alert(e.message); }
}

// --- upload ---

$('pickFiles').addEventListener('click', () => $('files').click());
$('pickFolder').addEventListener('click', () => $('folder').click());
$('files').addEventListener('change', e => { queueFiles([...e.target.files].map(f => ({ file: f, rel: f.name }))); e.target.value = ''; });
$('folder').addEventListener('change', e => {
  queueFiles([...e.target.files].map(f => ({ file: f, rel: f.webkitRelativePath || f.name })));
  e.target.value = '';
});
if (!('webkitdirectory' in document.createElement('input'))) $('pickFolder').hidden = true;

function dropZone(node, onDrop) {
  node.addEventListener('dragover', e => { e.preventDefault(); node.classList.add('over'); });
  node.addEventListener('dragleave', () => node.classList.remove('over'));
  node.addEventListener('drop', e => { e.preventDefault(); node.classList.remove('over'); onDrop(e.dataTransfer); });
}

dropZone($('drop'), async dt => {
  // webkitGetAsEntry must be called synchronously, before any await
  const entries = [...(dt.items || [])].map(i => i.webkitGetAsEntry ? i.webkitGetAsEntry() : null).filter(Boolean);
  const out = [];
  if (!entries.length) { for (const f of dt.files) out.push({ file: f, rel: f.name }); }
  else for (const en of entries) await walkEntry(en, '', out);
  queueFiles(out);
});

async function walkEntry(entry, prefix, out) {
  if (entry.isFile) {
    const f = await new Promise((res, rej) => entry.file(res, rej));
    out.push({ file: f, rel: prefix + entry.name });
  } else if (entry.isDirectory) {
    const reader = entry.createReader();
    for (;;) {
      const batch = await new Promise((res, rej) => reader.readEntries(res, rej));
      if (!batch.length) break;
      for (const c of batch) await walkEntry(c, prefix + entry.name + '/', out);
    }
  }
}

let uploading = false, cancelled = false, xhr = null;
const pending = [];
$('cancel').addEventListener('click', () => { cancelled = true; pending.length = 0; if (xhr) xhr.abort(); });

function destination() {
  let d = $('destRoot').value;
  if ($('destFolder').value) d += '/' + $('destFolder').value;
  const nf = $('destNew').value.trim();
  if (nf) d += '/' + nf.split('/').map(cleanName).filter(Boolean).join('/');
  return d;
}

function queueFiles(list) {
  const dest = destination();
  let skipped = 0;
  for (const it of list) {
    const parts = it.rel.split('/').filter(Boolean);
    const name = parts[parts.length - 1] || '';
    if (parts.some(p => p.startsWith('.'))) continue;           // .DS_Store, hidden folders
    if (!ALLOWED.includes(ext(name))) { skipped++; continue; }
    const path = dest + '/' + parts.map(cleanName).join('/');
    const li = el('li', {}, el('span', { class: 'n', title: path }, path.slice(path.indexOf('/') + 1)),
      el('progress', { max: 1, value: 0 }), el('span', { class: 's' }, 'waiting'));
    $('queueList').append(li);
    pending.push({ file: it.file, path, li });
  }
  $('queue').hidden = false;
  if (skipped) $('queueList').prepend(el('li', { class: 'fail' }, el('span', { class: 'n' }, skipped + ' file(s) skipped: not audio or cover image')));
  if (!uploading) runQueue();
}

async function runQueue() {
  uploading = true; cancelled = false;
  $('cancel').disabled = false;
  let done = 0, ok = 0, failed = 0;
  const total = () => done + pending.reduce((a, p) => a + p.file.size, 0);
  while (pending.length && !cancelled) {
    const job = pending.shift();
    const tot = total();
    const bar = job.li.querySelector('progress'), st = job.li.querySelector('.s');
    st.textContent = 'sending';
    job.li.scrollIntoView({ block: 'nearest' });
    try {
      await put(job, done, tot, sent => {
        bar.value = job.file.size ? sent / job.file.size : 1;
        $('totalBar').value = tot ? (done + sent) / tot : 1;
        $('totalText').textContent = size(done + sent) + ' / ' + size(tot);
      });
      bar.value = 1; st.textContent = 'done'; job.li.className = 'done'; ok++;
    } catch (e) {
      st.textContent = e.message; job.li.className = 'fail'; failed++;
      if (e instanceof Unauthorized) break;
    }
    done += job.file.size;
  }
  for (const p of pending.splice(0)) { p.li.className = 'fail'; p.li.querySelector('.s').textContent = 'cancelled'; }
  $('totalText').textContent = (cancelled ? 'Cancelled. ' : 'Finished. ') + ok + ' sent' + (failed ? ', ' + failed + ' failed' : '');
  $('cancel').disabled = true;
  uploading = false; xhr = null;
  loadMusic();
}

function put(job, done, tot, progress) {
  return new Promise((resolve, reject) => {
    xhr = new XMLHttpRequest();
    xhr.open('PUT', '/api/files?path=' + encodeURIComponent(job.path));
    xhr.setRequestHeader('X-Dock', '1');
    xhr.setRequestHeader('X-Dock-Done', String(done));
    xhr.setRequestHeader('X-Dock-Total', String(tot));
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    xhr.upload.onprogress = e => progress(e.loaded);
    xhr.onload = () => {
      let j = {};
      try { j = JSON.parse(xhr.responseText); } catch (e) { /* empty */ }
      if (xhr.status === 401) { showLogin(); reject(new Unauthorized('signed out')); }
      else if (xhr.status >= 200 && xhr.status < 300) resolve(j);
      else reject(new Error(j.error || 'HTTP ' + xhr.status));
    };
    xhr.onerror = () => reject(new Error('connection lost'));
    xhr.onabort = () => reject(new Error('cancelled'));
    xhr.send(job.file);
  });
}

// ---------------- Radio ----------------

loaders.radio = loadRadio;
$('reloadRadio').addEventListener('click', loadRadio);
$('addStation').addEventListener('click', () => { addStationRow('', ''); $('stations').lastChild.querySelector('input').focus(); });
$('saveRadio').addEventListener('click', saveRadio);

async function loadRadio() {
  try {
    const r = await api('GET', '/api/radio');
    $('stations').textContent = '';
    for (const s of r.stations) addStationRow(s.name, s.url);
    say($('radioMsg'), r.exists ? r.stations.length + ' stations' : 'No radio.txt yet; it is created when you save.');
  } catch (e) { if (!(e instanceof Unauthorized)) say($('radioMsg'), e.message, 'err'); }
}

function addStationRow(name, url) {
  const tr = el('tr', {},
    el('td', {}, el('input', { value: name, placeholder: 'Name', 'aria-label': 'Name' })),
    el('td', {}, el('input', { value: url, placeholder: 'https://…', 'aria-label': 'Stream URL', inputmode: 'url', spellcheck: 'false' })),
    el('td', { class: 'acts' },
      el('button', { type: 'button', class: 'mini', title: 'Move up', onclick: () => { if (tr.previousSibling) tr.parentNode.insertBefore(tr, tr.previousSibling); } }, '▲'),
      el('button', { type: 'button', class: 'mini', title: 'Move down', onclick: () => { if (tr.nextSibling) tr.parentNode.insertBefore(tr.nextSibling, tr); } }, '▼'),
      el('button', { type: 'button', class: 'mini', onclick: () => testStation(tr) }, 'Test'),
      el('button', { type: 'button', class: 'mini danger', onclick: () => tr.remove() }, 'Remove')));
  $('stations').append(tr);
}

function testStation(tr) {
  const p = $('player');
  const [n, u] = [...tr.querySelectorAll('input')].map(i => i.value.trim());
  if (p.dataset.url === u && !p.paused) { p.pause(); p.removeAttribute('src'); p.load(); p.dataset.url = ''; $('playing').textContent = ''; return; }
  if (!/^https?:\/\//.test(u)) { $('playing').textContent = 'Enter an http(s) URL first.'; return; }
  p.dataset.url = u;
  p.src = u;
  $('playing').textContent = 'Connecting to ' + (n || u) + ' …';
  p.onplaying = () => { $('playing').textContent = '▶ Playing ' + (n || u) + ' — press Test again to stop.'; };
  p.onerror = () => { $('playing').textContent = '✕ ' + (n || u) + ' does not play in this browser (the phone may still manage).'; };
  p.play().catch(() => {});
}

async function saveRadio() {
  const stations = [...$('stations').children].map(tr => {
    const [name, url] = [...tr.querySelectorAll('input')].map(i => i.value.trim());
    return { name, url };
  }).filter(s => s.name || s.url);
  try { await api('PUT', '/api/radio', { stations }); say($('radioMsg'), 'Saved ' + stations.length + ' stations.', 'ok'); }
  catch (e) { if (!(e instanceof Unauthorized)) say($('radioMsg'), e.message, 'err'); }
}

// ---------------- 2FA ----------------

loaders.twofa = () => {
  if (!('BarcodeDetector' in window)) say($('qrNote'), 'This browser cannot read QR codes. Paste the otpauth:// link instead (most sites show it under “can’t scan?”).');
};
$('pickQr').addEventListener('click', () => $('qrFile').click());
$('qrFile').addEventListener('change', e => { if (e.target.files[0]) readQr(e.target.files[0]); e.target.value = ''; });
dropZone($('qrDrop'), dt => { const f = [...dt.files].find(f => f.type.startsWith('image/')); if (f) readQr(f); });
document.addEventListener('paste', e => {
  if (current !== 'twofa') return;
  const item = [...(e.clipboardData ? e.clipboardData.items : [])].find(i => i.type.startsWith('image/'));
  if (item) { e.preventDefault(); readQr(item.getAsFile()); }
});

async function readQr(file) {
  if (!('BarcodeDetector' in window)) { say($('qrNote'), 'This browser cannot read QR codes. Paste the otpauth:// link instead.', 'err'); return; }
  try {
    const det = new BarcodeDetector({ formats: ['qr_code'] });
    const bmp = await createImageBitmap(file);
    const codes = await det.detect(bmp);
    const hit = codes.map(c => c.rawValue).find(v => /^otpauth(-migration)?:\/\//i.test(v));
    if (!hit) { say($('qrNote'), codes.length ? 'That QR code is not a 2FA code.' : 'No QR code found in the image.', 'err'); return; }
    $('otpUri').value = hit;
    say($('qrNote'), 'QR code read. Press “Send to phone”.', 'ok');
  } catch (e) { say($('qrNote'), 'Could not read the image: ' + e.message, 'err'); }
}

let polling = null;
$('sendOtp').addEventListener('click', async () => {
  const uri = $('otpUri').value.trim();
  if (!uri) { say($('otpMsg'), 'Paste a link or drop a QR code first.', 'err'); return; }
  $('sendOtp').disabled = true;
  try {
    const r = await api('POST', '/api/2fa', { uri });
    $('otpUri').value = '';   // do not keep the secret on the page
    say($('otpMsg'), 'Confirm on the phone …');
    const started = Date.now();
    clearInterval(polling);
    polling = setInterval(async () => {
      try {
        const s = await api('GET', '/api/2fa?id=' + encodeURIComponent(r.id));
        if (s.state === 'waiting' || s.state === 'started') {
          if (Date.now() - started > 180000) { clearInterval(polling); say($('otpMsg'), 'No answer from the phone.', 'err'); $('sendOtp').disabled = false; }
          return;
        }
        clearInterval(polling); $('sendOtp').disabled = false;
        if (s.state === 'added') say($('otpMsg'), s.added > 1 ? s.added + ' codes added.' : 'Code added.', 'ok');
        else if (s.state === 'cancelled') say($('otpMsg'), 'Cancelled on the phone.', 'err');
        else say($('otpMsg'), s.error || 'Failed.', 'err');
      } catch (e) { clearInterval(polling); $('sendOtp').disabled = false; if (!(e instanceof Unauthorized)) say($('otpMsg'), e.message, 'err'); }
    }, 1000);
  } catch (e) {
    $('sendOtp').disabled = false;
    if (!(e instanceof Unauthorized)) say($('otpMsg'), e.message, 'err');
  }
});

// ---------------- Launcher (Bold) ----------------

let L = null;   // { view, views, apps:Map pkg->{name}, order:[pkg], hidden:[pkg], favourites:[3], grid:[pkg|''] }
loaders.launcher = loadLauncher;
$('reloadLauncher').addEventListener('click', loadLauncher);
$('saveLauncher').addEventListener('click', saveLauncher);
$('addPage').addEventListener('click', () => { if (!L) return; for (let i = 0; i < 6; i++) L.grid.push(''); gridNote = ''; drawGrid(); });

async function loadLauncher() {
  say($('launcherMsg'), 'Loading …'); say($('launcherSaved'), '');
  try {
    const j = await api('GET', '/api/launcher');
    const apps = new Map(j.apps.map(a => [a.pkg, a]));
    const order = (j.order || []).filter(p => apps.has(p));
    for (const a of j.apps) if (!a.hidden && !order.includes(a.pkg)) order.push(a.pkg);
    const hidden = j.apps.filter(a => a.hidden && !order.includes(a.pkg)).map(a => a.pkg);
    const grid = (j.grid || []).slice();
    while (grid.length === 0 || grid.length % 6) grid.push('');
    const fav = (j.favourites || []).slice(0, 3);
    while (fav.length < 3) fav.push('');
    L = { view: j.view || 0, views: j.views || [], apps, order, hidden, favourites: fav, grid };
    sel = null; gridNote = ''; normalize();
    say($('launcherMsg'), '');
    $('launcherBody').hidden = false;
    drawLauncher();
  } catch (e) {
    $('launcherBody').hidden = true;
    if (!(e instanceof Unauthorized)) say($('launcherMsg'), e.message, 'err');
  }
}

const appName = p => (L.apps.get(p) || { name: p }).name;

function appOptions(selected, blank) {
  const s = el('select', {});
  s.append(el('option', { value: '' }, blank));
  const all = [...L.apps.values()].sort((a, b) => a.name.localeCompare(b.name));
  for (const a of all) s.append(el('option', { value: a.pkg }, a.name));
  s.value = L.apps.has(selected) ? selected : '';
  return s;
}

function drawLauncher() {
  const v = $('views'); v.textContent = '';
  L.views.forEach((name, i) => {
    const r = el('input', { type: 'radio', name: 'view', value: i, checked: i === L.view });
    r.addEventListener('change', () => { L.view = i; });
    v.append(el('label', {}, r, name));
  });
  const f = $('favs'); f.textContent = '';
  L.favourites.forEach((p, i) => {
    const s = appOptions(p, '(empty)');
    s.addEventListener('change', () => { L.favourites[i] = s.value; drawGrid(); });
    f.append(el('label', {}, (i + 1) + '', s));
  });
  drawOrder();
}

// The menu order itself is no longer edited here; the order list only tracks which apps are visible.
function drawOrder() { drawGrid(); }


// ---------- Home screen grid: a live preview of Bold's 3 × 2 pages ----------
//
// Bold keeps every visible app on a page: an app that is missing goes to the first gap from page 2,
// hidden apps leave a gap, and empty pages are skipped. normalize() applies the same rules, so the
// preview is exactly what the phone will show. Taking an app off the pages means hiding it.

const SVGNS = 'http://www.w3.org/2000/svg';
const C = { bg: '#000e00', fg: '#eeeeee', sec: '#aaaaaa', ter: '#888888', line: '#333333', line2: '#444444',
  focus: '#efefeb', onFocus: '#111111', accent: '#ffb157' };

function svg(tag, attrs, ...kids) {
  const e = document.createElementNS(SVGNS, tag);
  for (const [k, v] of Object.entries(attrs || {})) if (v != null) e.setAttribute(k, v);
  for (const k of kids.flat(Infinity)) if (k != null) e.append(k instanceof Node ? k : String(k));
  return e;
}

/** The app's line icon (as on the phone), or its initial in a circle. */
function appIcon(pkg, cx, cy, size, color) {
  const paths = ICON_PATHS[APP_ICONS[pkg]];
  if (paths) return svg('g', { transform: `translate(${cx - size / 2} ${cy - size / 2}) scale(${size / 24})`, fill: 'none',
    stroke: color, 'stroke-width': 2, 'stroke-linecap': 'round', 'stroke-linejoin': 'round' }, paths.map(d => svg('path', { d })));
  const n = appName(pkg) || '?';
  return svg('g', {},
    svg('circle', { cx, cy, r: size * 0.42, fill: 'none', stroke: color, 'stroke-width': size / 12 }),
    svg('text', { x: cx, y: cy + size * 0.18, 'text-anchor': 'middle', 'font-size': size * 0.5, fill: color }, n[0].toUpperCase()));
}
const uiIcon = (name, cx, cy, size, color) => svg('g', { transform: `translate(${cx - size / 2} ${cy - size / 2}) scale(${size / 24})`,
  fill: 'none', stroke: color, 'stroke-width': 2, 'stroke-linecap': 'round', 'stroke-linejoin': 'round' }, (ICON_PATHS[name] || []).map(d => svg('path', { d })));

/** Apply Bold's rules: hidden → gap, missing visible apps into the first gap from page 2, whole pages. */
function normalize() {
  const visible = new Set(L.order);
  const g = L.grid.map(p => (visible.has(p) ? p : ''));
  for (let i = 0; i < g.length; i++) if (g[i] && g.indexOf(g[i]) !== i) g[i] = '';   // no doubles
  const moved = [];
  for (const p of L.order) {
    if (g.includes(p)) continue;
    let free = -1;
    for (let i = 6; i < g.length; i++) if (!g[i]) { free = i; break; }
    if (free < 0) { while (g.length < 6) g.push(''); free = g.length; g.push(p); } else g[free] = p;
    moved.push(p);
  }
  while (g.length === 0 || g.length % 6) g.push('');
  L.grid = g;
  return moved;
}

const pageOf = i => Math.floor(i / 6) + 1;
let sel = null;      // tap-to-move: { pkg, from } (from = slot index, or -1 for the hidden tray)
let drag = null;     // pointer drag in progress
let gridNote = '';

function drawGrid() {
  const box = $('grid'); box.textContent = '';
  const pages = L.grid.length / 6;
  const real = []; for (let pg = 0; pg < pages; pg++) if (L.grid.slice(pg * 6, pg * 6 + 6).some(Boolean)) real.push(pg);
  for (let pg = 0; pg < pages; pg++) {
    const empty = !real.includes(pg);
    const shown = empty ? '–' : String(real.indexOf(pg) + 1).padStart(2, '0');
    const s = svg('svg', { viewBox: '0 0 320 240', class: 'screen', role: 'img', 'aria-label': 'Page ' + (pg + 1) });
    s.append(svg('rect', { width: 320, height: 240, fill: C.bg }));
    s.append(svg('text', { x: 14, y: 21, 'font-size': 12, 'letter-spacing': 2, fill: C.sec }, 'APPLICATIONS'));
    s.append(svg('text', { x: 306, y: 21, 'font-size': 12, 'text-anchor': 'end', fill: C.sec }, shown + ' / ' + String(real.length).padStart(2, '0')));
    s.append(svg('rect', { x: 12, y: 32, width: 296, height: 1, fill: C.line }));
    for (let n = 0; n < 6; n++) {
      const i = pg * 6 + n, p = L.grid[i];
      const x = 12 + (n % 3) * 100, y = 39 + Math.floor(n / 3) * 77;
      const on = sel && sel.from === i;
      const t = svg('g', { class: 'tile' + (p ? ' full' : ''), 'data-slot': i });
      t.append(svg('rect', { class: 'hit', x, y, width: 96, height: 72, rx: 3, fill: on ? C.focus : 'transparent' }));
      t.append(svg('rect', { class: 'mark', x: x + .5, y: y + .5, width: 95, height: 71, rx: 3 }));
      if (p) {
        const col = on ? C.onFocus : C.fg;
        t.append(svg('text', { x: x + 8, y: y + 16, 'font-size': 11, fill: on ? '#666666' : C.ter }, n + 1));
        t.append(appIcon(p, x + 48, y + 24, 32, col));
        const name = appName(p);
        const long = name.length * 9.6 > 88;
        t.append(svg('text', { x: x + 48, y: y + 63, 'font-size': 18, 'text-anchor': 'middle', fill: col,
          textLength: long ? 88 : null, lengthAdjust: long ? 'spacingAndGlyphs' : null }, name));
        if (L.favourites.includes(p)) t.append(uiIcon('ic_star', x + 85, y + 12, 12, on ? '#666666' : C.sec));
        t.addEventListener('pointerdown', e => pressStart(e, p, i));
      } else {
        t.addEventListener('click', () => { if (sel) place(sel.pkg, sel.from, i); });
      }
      s.append(t);
    }
    s.append(svg('rect', { x: 12, y: 194, width: 296, height: 1, fill: C.line2 }));
    s.append(svg('text', { x: 15, y: 219, 'font-size': 12, fill: '#777777' }, '7'));
    s.append(uiIcon('ic_left', 42, 214, 17, C.fg));
    s.append(svg('text', { x: 138, y: 219, 'font-size': 12, fill: '#777777' }, '8'));
    s.append(uiIcon('ic_search', 164, 215, 15, C.fg));
    s.append(svg('text', { x: 274, y: 219, 'font-size': 12, fill: '#777777' }, '9'));
    s.append(uiIcon('ic_right', 299, 214, 17, C.fg));
    const cap = el('div', { class: 'cap' }, 'Page ' + (pg + 1) + (empty ? ' · empty, Bold skips it until it has an app' : ''),
      pages > 1 ? el('button', { type: 'button', class: 'mini quiet', onclick: () => removePage(pg) }, 'Remove page') : null);
    box.append(el('div', { class: 'page' }, cap, s));
  }
  // hidden tray: drop a tile here to hide it, drag from here onto a page to show it again
  const tray = $('tray'); tray.textContent = '';
  if (!L.hidden.length) tray.append(el('span', { class: 'small' }, 'Drop an app here to hide it from the home screen.'));
  for (const p of L.hidden.slice().sort((a, b) => appName(a).localeCompare(appName(b)))) {
    const c = el('span', { class: 'chip' + (sel && sel.from === -1 && sel.pkg === p ? ' on' : '') });
    const ic = svg('svg', { viewBox: '0 0 24 24', width: 18, height: 18 }); ic.append(appIcon(p, 12, 12, 22, 'currentColor'));
    c.append(ic, appName(p));
    c.addEventListener('pointerdown', e => pressStart(e, p, -1));
    tray.append(c);
  }
  const bar = $('gridSel'); bar.textContent = '';
  if (sel) {
    bar.append(el('span', {}, appName(sel.pkg) + ' selected: tap a slot to put it there. '),
      sel.from >= 0 ? el('button', { type: 'button', class: 'mini', onclick: () => { hideApp(sel.pkg); } }, 'Hide') : null, ' ',
      el('button', { type: 'button', class: 'mini quiet', onclick: () => { sel = null; drawGrid(); } }, 'Cancel'));
  } else if (gridNote) bar.append(el('span', { class: 'msg ok' }, gridNote));
}

/** Put pkg (from slot `from`, or -1 = hidden tray) into slot `to`; the app that was there swaps places. */
function place(pkg, from, to) {
  sel = null;
  const there = L.grid[to];
  if (from === -1) {
    L.hidden = L.hidden.filter(x => x !== pkg);
    if (!L.order.includes(pkg)) L.order.push(pkg);
    L.grid[to] = pkg;
  } else if (from !== to) {
    L.grid[to] = pkg; L.grid[from] = there || '';
  }
  const moved = normalize().filter(p => p !== pkg);
  gridNote = moved.length ? moved.map(p => appName(p) + ' moved to page ' + pageOf(L.grid.indexOf(p))).join(' · ') : '';
  drawOrder();
}

function hideApp(pkg) {
  sel = null;
  L.order = L.order.filter(x => x !== pkg);
  if (!L.hidden.includes(pkg)) L.hidden.push(pkg);
  L.favourites = L.favourites.map(f => (f === pkg ? '' : f));
  normalize(); gridNote = appName(pkg) + ' is hidden (still in the menu under “More apps”).';
  drawLauncher();
}

function removePage(pg) {
  const apps = L.grid.slice(pg * 6, pg * 6 + 6).filter(Boolean);
  L.grid.splice(pg * 6, 6);
  normalize();
  gridNote = apps.length ? apps.map(p => appName(p) + ' → page ' + pageOf(L.grid.indexOf(p))).join(' · ') : '';
  drawGrid();
}

// Pointer drag (mouse, pen and touch alike); a press without movement is a tap.
function pressStart(e, pkg, from) {
  if (e.button > 0) return;
  e.preventDefault();
  drag = { pkg, from, x: e.clientX, y: e.clientY, active: false, ghost: null, over: null };
  window.addEventListener('pointermove', pressMove);
  window.addEventListener('pointerup', pressEnd);
  window.addEventListener('pointercancel', pressCancel);
}

function dropTarget(x, y) {
  const at = document.elementFromPoint(x, y);
  if (!at) return null;
  const slot = at.closest('[data-slot]');
  if (slot) return { slot: +slot.getAttribute('data-slot'), node: slot };
  const tray = at.closest('#tray');
  if (tray) return { tray: true, node: tray };
  return null;
}

function pressMove(e) {
  if (!drag) return;
  if (!drag.active) {
    if (Math.hypot(e.clientX - drag.x, e.clientY - drag.y) < 6) return;
    drag.active = true; sel = null;
    const g = svg('svg', { viewBox: '0 0 96 72', width: 96 * 1.2, height: 72 * 1.2 });
    g.append(svg('rect', { width: 96, height: 72, rx: 3, fill: C.focus }), appIcon(drag.pkg, 48, 24, 32, C.onFocus),
      svg('text', { x: 48, y: 63, 'font-size': 16, 'text-anchor': 'middle', fill: C.onFocus }, appName(drag.pkg)));
    drag.ghost = el('div', { class: 'ghost' }); drag.ghost.append(g);
    document.body.append(drag.ghost);
    document.querySelectorAll(`[data-slot="${drag.from}"]`).forEach(n => n.classList.add('origin'));
    document.body.classList.add('dragging');
  }
  drag.ghost.style.transform = `translate(${e.clientX - 58}px, ${e.clientY - 43}px)`;
  const t = dropTarget(e.clientX, e.clientY);
  if (drag.over && (!t || drag.over !== t.node)) drag.over.classList.remove('target');
  if (t && !(t.tray && drag.from === -1)) { t.node.classList.add('target'); drag.over = t.node; } else drag.over = null;
}

function pressEnd(e) {
  const d = drag; pressCancel();
  if (!d) return;
  if (!d.active) {                                        // a tap
    if (sel && d.from >= 0 && sel.from !== d.from) { place(sel.pkg, sel.from, d.from); return; }
    sel = sel && sel.pkg === d.pkg ? null : { pkg: d.pkg, from: d.from };
    gridNote = ''; drawGrid(); return;
  }
  const t = dropTarget(e.clientX, e.clientY);
  if (!t) { drawGrid(); return; }
  if (t.tray) { if (d.from >= 0) hideApp(d.pkg); else drawGrid(); return; }
  place(d.pkg, d.from, t.slot);
}

function pressCancel() {
  window.removeEventListener('pointermove', pressMove);
  window.removeEventListener('pointerup', pressEnd);
  window.removeEventListener('pointercancel', pressCancel);
  if (drag) {
    if (drag.ghost) drag.ghost.remove();
    if (drag.over) drag.over.classList.remove('target');
    document.querySelectorAll('.origin').forEach(n => n.classList.remove('origin'));
    document.body.classList.remove('dragging');
  }
  drag = null;
}

async function saveLauncher() {
  const grid = L.grid.slice();
  for (let pg = grid.length / 6 - 1; pg >= 0; pg--) if (grid.slice(pg * 6, pg * 6 + 6).every(x => !x)) grid.splice(pg * 6, 6);   // Bold skips empty pages
  while (grid.length && !grid[grid.length - 1]) grid.pop();
  const body = { view: L.view, order: L.order, hidden: L.hidden, favourites: L.favourites, grid };
  try { await api('PUT', '/api/launcher', body); say($('launcherSaved'), 'Saved. Bold shows it next time it opens.', 'ok'); }
  catch (e) { if (!(e instanceof Unauthorized)) say($('launcherSaved'), e.message, 'err'); }
}

// ---------------- Phone ----------------

loaders.phone = loadPhone;
$('reloadPhone').addEventListener('click', loadPhone);

async function loadPhone() {
  const box = $('status');
  try {
    const s = await api('GET', '/api/status');
    const kv = (rows) => el('dl', { class: 'kv' }, rows.filter(r => r[1] != null).map(([k, v]) => [el('dt', {}, k), el('dd', {}, v)]));
    const b = s.battery || {}, w = s.wifi || {}, d = s.device || {};
    box.textContent = '';
    box.append(
      el('h3', {}, 'Battery'), kv([['Level', b.percent + '%' + (b.charging ? ' (charging)' : b.plugged ? ' (plugged in)' : '')], ['Temperature', b.temperature + ' °C']]),
      el('h3', {}, 'Storage'), kv([['Free', size(s.storage.free) + ' of ' + size(s.storage.total)]]),
      el('h3', {}, 'Wi-Fi'), kv([['Network', w.ssid], ['Address', w.address], ['Signal', w.rssi != null ? w.rssi + ' dBm' : null],
        ['Link', w.linkMbps != null ? w.linkMbps + ' Mbit/s' + (w.frequency ? ' · ' + (w.frequency / 1000).toFixed(1) + ' GHz' : '') : null]]),
      el('h3', {}, 'Device'), kv([['Model', d.model], ['Android', d.android], ['Build', d.build], ['Up for', Math.floor(d.uptimeMin / 60) + ' h ' + (d.uptimeMin % 60) + ' min']]),
      el('h3', {}, 'repunkt apps'),
      kv(s.apps.map(a => [a.name, a.version + ' (' + a.code + ') · ' + a.package + ' · ' + new Date(a.updated).toLocaleDateString()])));
  } catch (e) { if (!(e instanceof Unauthorized)) { box.textContent = ''; box.append(el('p', { class: 'msg err' }, e.message)); } }
}

boot();
