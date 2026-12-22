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
  for (const k of kids.flat()) if (k != null) e.append(k instanceof Node ? k : String(k));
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
$('addPage').addEventListener('click', () => { if (!L) return; for (let i = 0; i < 6; i++) L.grid.push(''); drawGrid(); });
$('dropPage').addEventListener('click', () => {
  if (!L || L.grid.length <= 6) return;
  const last = L.grid.slice(-6);
  if (last.some(Boolean) && !confirm('The last page has apps on it. Remove them from the grid?')) return;
  L.grid.splice(-6); drawGrid();
});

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
    s.addEventListener('change', () => { L.favourites[i] = s.value; });
    f.append(el('label', {}, (i + 1) + '', s));
  });
  drawOrder(); drawGrid();
}

let dragPkg = null;

function drawOrder() {
  const ul = $('order'); ul.textContent = '';
  L.order.forEach((p, i) => {
    const li = el('li', { draggable: 'true' },
      el('span', { class: 'handle', title: 'Drag' }, '⋮⋮'),
      el('span', { class: 'name' }, appName(p), el('span', { class: 'pkg' }, p)),
      el('button', { type: 'button', class: 'mini', title: 'Up', disabled: i === 0, onclick: () => { moveOrder(i, i - 1); } }, '▲'),
      el('button', { type: 'button', class: 'mini', title: 'Down', disabled: i === L.order.length - 1, onclick: () => { moveOrder(i, i + 1); } }, '▼'),
      el('button', { type: 'button', class: 'mini', onclick: () => { L.order.splice(i, 1); L.hidden.push(p); drawOrder(); } }, 'Hide'));
    li.addEventListener('dragstart', e => { dragPkg = p; li.classList.add('drag'); e.dataTransfer.effectAllowed = 'move'; e.dataTransfer.setData('text/plain', p); });
    li.addEventListener('dragend', () => { dragPkg = null; li.classList.remove('drag'); });
    li.addEventListener('dragover', e => { if (dragPkg && L.order.includes(dragPkg)) { e.preventDefault(); li.classList.add('target'); } });
    li.addEventListener('dragleave', () => li.classList.remove('target'));
    li.addEventListener('drop', e => {
      e.preventDefault(); li.classList.remove('target');
      const from = L.order.indexOf(dragPkg);
      if (from >= 0 && from !== i) moveOrder(from, i);
    });
    ul.append(li);
  });
  const h = $('hidden'); h.textContent = '';
  if (!L.hidden.length) h.append(el('li', { class: 'small' }, 'No hidden apps.'));
  L.hidden.slice().sort((a, b) => appName(a).localeCompare(appName(b))).forEach(p => {
    h.append(el('li', {},
      el('span', { class: 'name' }, appName(p), el('span', { class: 'pkg' }, p)),
      el('button', { type: 'button', class: 'mini', onclick: () => { L.hidden = L.hidden.filter(x => x !== p); L.order.push(p); drawOrder(); } }, 'Show')));
  });
}

function moveOrder(from, to) {
  if (to < 0 || to >= L.order.length) return;
  const [p] = L.order.splice(from, 1);
  L.order.splice(to, 0, p);
  drawOrder();
}

let dragSlot = -1;

function drawGrid() {
  const box = $('grid'); box.textContent = '';
  for (let page = 0; page < L.grid.length / 6; page++) {
    const slots = el('div', { class: 'slots' });
    for (let j = 0; j < 6; j++) {
      const i = page * 6 + j, p = L.grid[i];
      const sel = appOptions(p, '(gap)');
      sel.addEventListener('change', () => {
        const old = L.grid.indexOf(sel.value);
        if (sel.value && old >= 0 && old !== i) L.grid[old] = L.grid[i];   // swap if already placed
        L.grid[i] = sel.value; drawGrid();
      });
      const slot = el('div', { class: 'slot' + (p ? ' full' : ''), draggable: p ? 'true' : null },
        el('span', { class: 'name' }, p ? appName(p) : ''), sel);
      slot.addEventListener('dragstart', e => { dragSlot = i; e.dataTransfer.effectAllowed = 'move'; e.dataTransfer.setData('text/plain', String(i)); });
      slot.addEventListener('dragend', () => { dragSlot = -1; });
      slot.addEventListener('dragover', e => { if (dragSlot >= 0) { e.preventDefault(); slot.classList.add('target'); } });
      slot.addEventListener('dragleave', () => slot.classList.remove('target'));
      slot.addEventListener('drop', e => {
        e.preventDefault(); slot.classList.remove('target');
        if (dragSlot >= 0 && dragSlot !== i) { const t = L.grid[i]; L.grid[i] = L.grid[dragSlot]; L.grid[dragSlot] = t; }
        dragSlot = -1; drawGrid();
      });
      slots.append(slot);
    }
    box.append(el('div', { class: 'page' }, el('div', { class: 'cap' }, 'Page ' + (page + 1)), slots));
  }
  $('dropPage').disabled = L.grid.length <= 6;
}

async function saveLauncher() {
  const grid = L.grid.slice();
  while (grid.length > 6 && grid.slice(-6).every(x => !x)) grid.splice(-6);   // drop empty trailing pages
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
