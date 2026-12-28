'use strict';

// ---------- basics ----------
const $ = id => document.getElementById(id);

// The access key arrives in the address once. Keep it for this browser and take it out of the address bar.
let key = '';
try { key = localStorage.getItem('rewind-key') || ''; } catch { /* storage is off */ }
if (location.hash.startsWith('#key=')) {
  key = location.hash.slice(5);
  try { localStorage.setItem('rewind-key', key); } catch { /* works until the page is reloaded */ }
  history.replaceState(null, '', '#/headset');
}

async function api(path, body, method) {
  const init = { method: method || (body === undefined ? 'GET' : 'POST'), headers: { 'X-Rewind-Key': key } };
  if (body !== undefined) init.body = body instanceof Blob ? body : JSON.stringify(body);
  let res;
  try { res = await fetch('/api/' + path, init); } catch { throw new Error('Quest Rewind is not running any more. Start it again.'); }
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || 'Something went wrong (' + res.status + ')');
  return data;
}

// Builds elements without innerHTML, so names and changelogs from the internet can never run as code.
function h(tag, props, ...kids) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (v === undefined || v === null || v === false) continue;
    if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
    else if (k in e && k !== 'list' && !k.startsWith('aria')) e[k] = v;
    else e.setAttribute(k, v === true ? '' : v);
  }
  e.append(...kids.flat(9).filter(x => x !== null && x !== undefined && x !== false && x !== ''));
  return e;
}

function toast(text) {
  const t = h('div', { className: 'toast' }, text);
  $('toasts').append(t);
  setTimeout(() => t.remove(), 7000);
}

/** A button that disables itself while its action runs and reports failures. */
function btn(label, action, cls) {
  return h('button', {
    type: 'button', className: cls || '', onclick: async ev => {
      const b = ev.currentTarget;
      b.disabled = true;
      try { await action(); } catch (e) { toast(e.message); } finally { b.disabled = false; }
    }
  }, label);
}

const size = n => !n ? '' : n >= 2 ** 30 ? (n / 2 ** 30).toFixed(1) + ' GB' : n >= 2 ** 20 ? Math.round(n / 2 ** 20) + ' MB' : Math.max(1, Math.round(n / 1024)) + ' KB';
const count = (n, word) => n + ' ' + word + (n === 1 ? '' : 's');
const day = ms => ms ? new Date(ms).toLocaleDateString(undefined, { year: 'numeric', month: 'short', day: 'numeric' }) : '';
const join = (...x) => x.filter(Boolean).join(' · ');
const thumb = (src, cls) => src && src.startsWith('https://') ? h('img', { className: cls, src, alt: '', loading: 'lazy', referrerPolicy: 'no-referrer', onerror: e => e.target.replaceWith(h('div', { className: cls })) }) : h('div', { className: cls });

function dialog(title, ...body) {
  const d = $('dialog');
  d.replaceChildren(h('h2', null, title), ...body.flat().filter(Boolean));
  if (!d.open) d.showModal();
  return d;
}
const closeDialog = () => $('dialog').close();
const cancel = () => h('button', { type: 'button', onclick: closeDialog }, 'Cancel');
function check(text, on) {
  const input = h('input', { type: 'checkbox', checked: on });
  return { input, row: h('label', { className: 'check' }, input, h('span', null, text)) };
}
const checkedNow = c => c.input.checked;

// ---------- state ----------
let state = null;
const PAGES = [['headset', 'Headset'], ['browse', 'Browse'], ['library', 'Library'], ['downloads', 'Activity'], ['settings', 'Settings']];
const connected = () => !!state && state.device.connected;
const onHeadset = () => !!state && state.device.kind === 'headset';
const active = d => d.status === 'running' || d.status === 'queued';

let seen = null;
async function poll() {
  try {
    const next = await api('state');
    // Announce anything that finished since the last look, whichever page is open.
    const all = [...next.downloads.map(d => ['d' + d.id, d.status, d.name + ' ' + d.version]), ...next.jobs.map(j => ['j' + j.id, j.status, j.title])];
    if (seen) for (const [id, st, name] of all) if (seen.get(id) !== st && (st === 'done' || st === 'failed')) toast(st === 'failed' ? name + ' failed. See Activity.' : id[0] === 'd' ? name + ' was added to your library.' : name + ': done.');
    const finished = seen && all.some(([id, st]) => seen.has(id) && seen.get(id) !== st && st === 'done');
    const was = state && state.device.connected;
    // On the headset, logging in happens in a separate window.
    const login = state && state.settings.loggedIn !== next.settings.loggedIn;
    seen = new Map(all.map(([id, st]) => [id, st]));
    state = next;
    drawHeader();
    if (page === 'downloads') tasks();
    if ((login && page === 'settings') || (finished || was !== next.device.connected) && (page === 'headset' || page === 'library') && !$('dialog').open) render();
  } catch (e) {
    $('link').textContent = e.message;
    $('link').className = 'link';
  }
  setTimeout(poll, state && (state.downloads.some(active) || state.jobs.some(active)) ? 1000 : 3000);
}

function drawHeader() {
  const busy = state ? state.downloads.filter(active).length + state.jobs.filter(active).length : 0;
  $('nav').replaceChildren(...PAGES.map(([id, name]) => h('a', { href: '#/' + id, 'aria-current': page === id || (page === 'app' && id === 'browse') ? 'page' : null }, name, id === 'downloads' && busy ? h('span', { className: 'count' }, String(busy)) : null)));
  if (!state) return;
  $('link').textContent = connected() ? state.device.name || 'Headset connected' : 'No headset';
  $('link').className = 'link' + (connected() ? ' on' : '');
}

// ---------- pages ----------
let page = '', turn = 0;
async function render() {
  const [, p, arg] = (location.hash || '#/headset').split('/');
  const mine = ++turn;
  const moved = page !== p;
  page = p;
  drawHeader();
  const main = $('main');
  if (moved) main.replaceChildren(h('p', { className: 'muted' }, 'Loading…'));
  let out;
  try {
    if (!state) state = await api('state');
    out = await (views[p] || views.headset)(decodeURIComponent(arg || ''));
  } catch (e) { out = [h('div', { className: 'empty' }, h('p', null, e.message), h('div', { className: 'row' }, btn('Try again', render)))]; }
  // A slower, older page must not overwrite the one that was opened after it.
  if (mine !== turn) return;
  main.replaceChildren(...[out].flat(9).filter(Boolean));
  drawHeader();
  if (moved) window.scrollTo(0, 0);
  if (page === 'downloads') tasks();
}
const go = to => { if (location.hash === '#/' + to) render(); else location.hash = '#/' + to; };

const views = {
  async headset() {
    const d = state.device;
    if (!d.connected) return connectPage(d);
    const apps = await api('device/apps');
    const filter = h('input', { type: 'search', placeholder: 'Filter installed apps', 'aria-label': 'Filter installed apps', oninput: () => { for (const li of list.children) li.hidden = !li.dataset.q.includes(filter.value.toLowerCase()); } });
    const list = h('ul', { className: 'list' }, apps.map(a => {
      const li = h('li', null,
        thumb(a.img, 'thumb'),
        h('div', { className: 'grow' }, h('div', { className: 'name' }, a.name || a.package, a.drifted && h('span', { className: 'tag warn' }, 'Updated away from ' + a.pin.version), a.pin && !a.drifted && h('span', { className: 'tag good' }, 'Pinned')),
          h('div', { className: 'muted small num' }, join(a.version, 'build ' + a.versionCode, a.name && a.package))),
        h('div', { className: 'row' },
          a.drifted && a.pin.buildId && btn('Go back to ' + a.pin.version, () => installDialog(a.pin.buildId), 'primary'),
          btn('Versions', async () => { const id = a.appId || (await api('device/resolve', { package: a.package })).id; go('app/' + id); }),
          btn('Back up', () => backupDialog(a)),
          btn('More', () => moreDialog(a))));
      li.dataset.q = (a.name + ' ' + a.package).toLowerCase();
      return li;
    }));
    return [h('div', { className: 'top' }, h('div', null, h('h1', null, 'Installed on ' + (d.name || 'your headset')), h('p', { className: 'muted' }, count(apps.length, 'app'))),
      h('div', { className: 'row' }, filter, d.canAdb && !/:\d+$/.test(d.serial || '') && btn('Go wireless', () => act({ name: 'wireless' })), devicePicker(d))),
    apps.length ? list : h('div', { className: 'empty' }, h('p', null, 'No store or sideloaded apps are installed.'))];
  },

  async browse() {
    const input = h('input', { type: 'search', placeholder: 'App name, or a meta.com store link', 'aria-label': 'Search for an app' });
    const results = h('div');
    const form = h('form', { className: 'search', onsubmit: async ev => {
      ev.preventDefault();
      results.replaceChildren(h('p', { className: 'muted' }, 'Searching…'));
      try {
        const r = await api('search?q=' + encodeURIComponent(input.value));
        results.replaceChildren(...[problems(r.problems), r.results.length ? cards(r.results) : h('div', { className: 'empty' }, h('p', null, 'Nothing found. Try a shorter name, or paste the app\'s link from meta.com.'))].filter(Boolean));
      } catch (e) { results.replaceChildren(h('p', { className: 'bad' }, e.message)); }
    } }, input, h('button', { className: 'primary' }, 'Search'));
    const known = await api('apps');
    const own = known.filter(a => a.owned), rest = known.filter(a => !a.owned);
    results.append(...[
      own.length ? [h('h2', null, 'Apps you own'), cards(own)] : null,
      rest.length ? [h('h2', null, 'Looked up before'), cards(rest)] : null,
      !known.length ? h('div', { className: 'empty' }, h('p', null, 'Search for an app, or load every app on your account.')) : null
    ].flat().filter(Boolean));
    return [h('div', { className: 'top' }, h('h1', null, 'Browse apps'), state.settings.loggedIn ? btn('Load my apps', async () => { const r = await api('library', {}); toast('Loaded ' + count(r.count, 'app') + ' from your account.'); render(); }) : btn('Log in to load my apps', loginDialog)), form, results];
  },

  async app(id) {
    let { app } = await api('app?id=' + encodeURIComponent(id));
    let trouble = null;
    // Show stored data when it is recent; otherwise ask the sources again.
    if (!app || !app.refreshed || Date.now() - app.refreshed > 3600e3) {
      try { const r = await api('refresh', { id }); app = r.app; trouble = problems(r.problems); }
      catch (e) { if (!app || !app.versions.length) throw e; trouble = h('div', { className: 'note' }, 'Showing saved versions. ' + e.message); }
    }
    const { builds } = await api('builds');
    let installed = null;
    if (connected() && app.package) installed = (await api('device/apps').catch(() => [])).find(a => a.package === app.package);
    const have = v => builds.find(b => b.binaryId === v.id) || builds.find(b => b.package === app.package && b.versionCode === v.versionCode);
    const pc = app.platform === 'PC';
    const row = v => {
      const b = have(v);
      return h('li', null,
        h('div', { className: 'grow' },
          h('div', { className: 'name' }, v.version || 'Unnamed version',
            installed && installed.versionCode === v.versionCode && h('span', { className: 'tag good' }, 'Installed'),
            b && h('span', { className: 'tag good' }, 'In your library'),
            v.available === false && h('span', { className: 'tag warn' }, 'Unlisted')),
          h('div', { className: 'muted small num' }, join(day(v.created * 1000), 'build ' + v.versionCode, size(v.size), (v.channels || []).join(', '))),
          v.changelog && h('details', null, h('summary', null, 'What changed'), h('div', { className: 'changes' }, v.changelog))),
        !pc && (b ? btn('Install', () => installDialog(b.id), 'primary') : btn('Download', () => downloadDialog(app, v))));
    };
    const hide = check('Only versions Meta still offers', app.versions.some(v => v.available));
    const text = h('input', { type: 'search', placeholder: 'Filter versions', 'aria-label': 'Filter versions' });
    const list = h('ul', { className: 'list' });
    let limit = 100;
    const draw = () => {
      const q = text.value.toLowerCase();
      const rows = app.versions.filter(v => (!checkedNow(hide) || v.available) && (v.version + ' ' + v.versionCode + ' ' + (v.changelog || '')).toLowerCase().includes(q));
      // Big games have thousands of builds, so draw them in batches.
      list.replaceChildren(...(rows.length ? rows.slice(0, limit).map(row) : [h('li', { className: 'muted' }, 'No versions match.')]));
      if (rows.length > limit) list.append(h('li', null, h('span', { className: 'grow muted' }, 'Showing ' + limit + ' of ' + rows.length), btn('Show more', () => { limit += 200; draw(); })));
    };
    hide.input.onchange = text.oninput = () => { limit = 100; draw(); };
    draw();
    const track = check('Watch for new versions', !!app.tracked), keep = check('Download new versions automatically', !!app.archive);
    track.input.onchange = () => api('flag', { id, flag: 'tracked', on: checkedNow(track) }).catch(e => toast(e.message));
    keep.input.onchange = () => { if (checkedNow(keep)) track.input.checked = true; api('flag', { id, flag: 'archive', on: checkedNow(keep) }).catch(e => toast(e.message)); };
    return [
      h('div', { className: 'hero' }, thumb(app.img, 'art'), h('div', { className: 'grow' }, h('h1', null, app.name),
        h('p', { className: 'muted' }, join(app.publisher, app.package)),
        installed && h('p', null, 'You have ' + installed.version + ' (build ' + installed.versionCode + ').'),
        pc && h('p', { className: 'bad' }, 'This is a PC (Rift) app. You can look at its versions, but not switch them here.'),
        !pc && track.row, !pc && keep.row)),
      trouble,
      h('div', { className: 'top' }, h('h2', { style: 'margin:0' }, count(app.versions.length, 'version')), h('div', { className: 'row' }, hide.row, text, btn('Refresh', async () => { await api('refresh', { id }); render(); }))),
      list,
      app.versions.some(v => v.available === false) && h('p', { className: 'muted small' }, 'Unlisted versions are no longer in any of Meta\'s release channels. Downloading them often fails.')];
  },

  async library() {
    const { builds, free, folder } = await api('builds');
    const pick = h('input', { type: 'file', accept: '.apk,.zip', hidden: true, onchange: async () => {
      const f = pick.files[0];
      if (!f) return;
      toast('Importing ' + f.name + '…');
      try { await api('build/import?name=' + encodeURIComponent(f.name), f, 'PUT'); toast('Imported.'); render(); } catch (e) { toast(e.message); }
      pick.value = '';
    } });
    const kinds = { download: 'Download', backup: 'Backup', auto: 'Automatic backup', import: 'Import' };
    const groups = Map.groupBy ? Map.groupBy(builds, b => b.package) : builds.reduce((m, b) => m.set(b.package, [...(m.get(b.package) || []), b]), new Map());
    return [
      h('div', { className: 'top' }, h('div', null, h('h1', null, 'Your library'), h('p', { className: 'muted' }, join(count(builds.length, 'build'), size(builds.reduce((n, b) => n + b.size, 0)) || null, size(free) + ' free'))), h('div', { className: 'row' }, pick, btn('Import APK or backup', () => pick.click()))),
      builds.length ? [...groups.values()].map(list => [
        h('h2', null, (list.find(b => b.kind === 'download') || list[0]).name),
        h('ul', { className: 'list' }, list.sort((a, b) => b.versionCode - a.versionCode || b.created - a.created).map(b => h('li', null,
          h('div', { className: 'grow' }, h('div', { className: 'name' }, b.version || 'Unnamed version', h('span', { className: 'tag' }, kinds[b.kind] || b.kind)),
            h('div', { className: 'muted small num' }, join('build ' + b.versionCode, size(b.size), day(b.created), b.obb.length ? 'with game data' : '', b.hasData ? 'with data files' : '')),
            b.note && h('div', { className: 'small' }, b.note), b.warning && h('div', { className: 'small bad' }, b.warning)),
          h('div', { className: 'row' }, btn('Install', () => installDialog(b.id), 'primary'), btn('Note', () => noteDialog(b)),
            !onHeadset() && h('a', { className: 'button', href: '/api/build/export?id=' + b.id + '&key=' + encodeURIComponent(key) }, 'Export'), btn('Delete', () => deleteDialog(b), 'danger')))))])
        : h('div', { className: 'empty' }, h('p', null, 'Downloads and backups are kept here, ready to install at any time.'), h('div', { className: 'row' }, h('a', { className: 'button', href: '#/browse' }, 'Find an app'))),
      h('p', { className: 'muted small' }, 'Stored in ', h('code', null, folder))];
  },

  async downloads() {
    const events = await api('events');
    return [h('h1', null, 'Activity'), h('div', { id: 'tasks' }),
      h('h2', null, 'New versions'),
      events.length ? h('ul', { className: 'list' }, events.slice(0, 100).map(e => h('li', null, h('a', { className: 'grow', href: '#/app/' + e.appId }, e.text), h('span', { className: 'muted small' }, day(e.time)))))
        : h('p', { className: 'muted' }, 'Turn on "Watch for new versions" for an app, and its updates show up here.')];
  },

  async settings() {
    const s = state.settings;
    const field = (label, input, hint) => h('label', { className: 'field' }, h('span', null, label), input, hint && h('span', { className: 'muted small' }, hint));
    const hmd = h('select', null, [['EUREKA', 'Quest 3'], ['PANTHER', 'Quest 3S'], ['SEACLIFF', 'Quest Pro'], ['HOLLYWOOD', 'Quest 2'], ['MONTEREY', 'Quest 1']].map(([v, n]) => h('option', { value: v, selected: v === s.hmd }, n)));
    const conn = h('input', { type: 'number', min: 1, max: 16, value: s.connections }), hours = h('input', { type: 'number', min: 0, max: 168, value: s.checkHours });
    const db = check('Also use OculusDB', s.useOculusDb), dbUrl = h('input', { type: 'url', value: s.oculusDb }), adb = h('input', { value: s.adbPath, placeholder: 'Found automatically' });
    const health = h('div', null, btn('Run check', async () => {
      const r = await api('health');
      health.replaceChildren(h('ul', { className: 'list' }, r.checks.map(c => h('li', null, h('span', { className: c.ok ? 'good' : 'bad' }, c.ok ? 'OK' : 'Problem'), h('div', { className: 'grow' }, h('div', { className: 'name' }, c.name), h('div', { className: 'muted small' }, c.text))))));
    }));
    const pick = h('input', { type: 'file', accept: '.json', hidden: true, onchange: async () => { try { const r = await api('catalog/import', pick.files[0]); toast('Added ' + count(r.added, 'version') + '.'); } catch (e) { toast(e.message); } pick.value = ''; } });
    return [h('h1', null, 'Settings'),
      h('h2', null, 'Meta account'),
      h('p', null, s.loggedIn ? 'You are logged in. Your token is stored only on this device and sent only to Meta.' : 'Log in to download versions of apps you own. You can browse without it.'),
      h('div', { className: 'row' }, btn(s.loggedIn ? 'Replace login' : 'Log in', loginDialog, s.loggedIn ? '' : 'primary'), s.loggedIn && btn('Log out', async () => { await api('logout', {}); state = await api('state'); render(); })),
      h('h2', null, 'Is everything working?'), health,
      h('h2', null, 'Options'),
      field('Headset to search for', hmd), field('Connections per download', conn, 'More can be faster. Lower it if downloads keep failing.'), field('Hours between checks for new versions', hours, '0 turns checking off.'),
      db.row, field('OculusDB address', dbUrl, 'A community database that remembers older versions. It never receives your login.'), state.device.canAdb && field('ADB location', adb),
      btn('Save', async () => { await api('settings', { hmd: hmd.value, connections: +conn.value, checkHours: +hours.value, useOculusDb: checkedNow(db), oculusDb: dbUrl.value, adbPath: adb.value }); state = await api('state'); toast('Saved.'); }, 'primary'),
      h('h2', null, 'Version database'),
      h('p', { className: 'muted' }, 'Every version you look up is remembered, even if the stores drop it. Share the file with others, or merge theirs into yours.'),
      h('div', { className: 'row' }, pick, !onHeadset() && h('a', { className: 'button', href: '/api/catalog/export?key=' + encodeURIComponent(key) }, 'Export'), btn('Import', () => pick.click())),
      h('p', { className: 'muted small', style: 'margin-top:32px' }, 'Quest Rewind ' + state.version + '. Not affiliated with Meta.')];
  }
};

function tasks() {
  const box = $('tasks');
  if (!box) return;
  const words = { queued: 'Waiting', running: 'Running', paused: 'Paused', failed: 'Failed', done: 'Done' };
  const open = new Set([...box.querySelectorAll('details[open]')].map(d => d.dataset.id));
  // Redrawing would drop keyboard focus from a button, so restore it by position.
  const buttons = [...box.querySelectorAll('button')], focus = buttons.indexOf(document.activeElement);
  const doIt = (what, d) => async () => { await api('download/' + what, { id: d.id }); state = await api('state'); tasks(); };
  box.replaceChildren(
    h('h2', null, 'Downloads'),
    state.downloads.length ? h('ul', { className: 'list' }, state.downloads.map(d => h('li', null,
      h('div', { className: 'grow' }, h('div', { className: 'name' }, d.name + ' ' + d.version), !['done', 'failed'].includes(d.status) && h('progress', { max: 1, value: d.total ? Math.min(1, d.done / d.total) : 0, 'aria-label': 'Download progress' }),
        h('div', { className: 'small num ' + (d.status === 'failed' ? 'bad' : 'muted') }, d.error || join(words[d.status], d.status !== 'done' && d.total ? (size(d.done) || '0 MB') + ' of ' + size(d.total) : size(d.total), d.status === 'running' && d.speed ? size(d.speed) + '/s' : '', d.status === 'running' && d.speed && d.total > d.done ? left((d.total - d.done) / d.speed) : ''))),
      h('div', { className: 'row' }, active(d) && btn('Pause', doIt('pause', d)), ['paused', 'failed'].includes(d.status) && btn(d.status === 'failed' ? 'Retry' : 'Resume', doIt('resume', d), 'primary'),
        d.status === 'done' && d.buildId && btn('Install', () => installDialog(d.buildId), 'primary'), btn(d.status === 'done' ? 'Clear' : 'Cancel', doIt('remove', d)))))) : h('p', { className: 'muted' }, 'No downloads.'),
    h('h2', null, 'Headset'),
    state.jobs.length ? h('ul', { className: 'list' }, state.jobs.map((j, i) => {
      const det = h('details', { open: open.has(j.id) || (i === 0 && j.status !== 'done') }, h('summary', null, 'Details'), h('div', { className: 'log' }, j.log.join('\n') || 'Waiting to start'));
      det.dataset.id = j.id;
      return h('li', null, h('div', { className: 'grow' }, h('div', { className: 'name' }, j.title), h('div', { className: 'small ' + (j.status === 'failed' ? 'bad' : 'muted') }, j.error || (j.status === 'running' ? j.log[j.log.length - 1] : words[j.status]) || 'Running'), det));
    })) : h('p', { className: 'muted' }, 'Installs and backups show up here.'));
  if (focus >= 0) { const b = box.querySelectorAll('button')[focus]; if (b) b.focus({ preventScroll: true }); }
}
const left = s => s < 90 ? Math.ceil(s) + ' s left' : s < 5400 ? Math.round(s / 60) + ' min left' : (s / 3600).toFixed(1) + ' h left';

const cards = list => h('div', { className: 'grid' }, list.map(a => h('a', { className: 'card', href: '#/app/' + a.id }, thumb(a.img, 'art'), h('div', null, h('span', { className: 'name' }, a.name), h('br'), h('span', { className: 'muted small' }, join(a.publisher, a.versionCount ? count(a.versionCount, 'version') : ''))))));
function problems(p) {
  const list = Object.entries(p || {});
  return list.length ? h('details', { className: 'note' }, h('summary', null, 'Some sources did not answer, so this may be incomplete'), list.map(([n, m]) => h('p', { className: 'small' }, n + ': ' + m))) : null;
}

// ---------- headset connection ----------
async function act(args) {
  const r = await api('device/action', args);
  if (r.message) toast(r.message);
  state = await api('state');
  render();
}
function devicePicker(d) {
  const ready = (d.devices || []).filter(x => x.state === 'device');
  return ready.length > 1 ? h('select', { 'aria-label': 'Headset', onchange: e => act({ name: 'select', serial: e.target.value }).catch(x => toast(x.message)) }, ready.map(x => h('option', { value: x.serial, selected: x.serial === d.serial }, x.name + ' (' + x.serial + ')'))) : null;
}
function connectPage(d) {
  if (!d.canAdb) return [h('h1', null, 'Headset'), h('p', null, d.message)];
  if (!d.adb) return [h('h1', null, 'Set up your headset connection'), h('p', null, 'Quest Rewind talks to your headset with ADB, a small tool made by Google. It is not on this computer yet.'), h('div', { className: 'row' }, btn('Install ADB', async () => { await act({ name: 'install-adb' }); }, 'primary')), h('p', { className: 'muted small' }, 'This downloads Google\'s platform-tools into the Quest Rewind folder.')];
  const ip = h('input', { placeholder: '192.168.1.20:5555', 'aria-label': 'Headset address' }), pair = h('input', { placeholder: '192.168.1.20:37123', 'aria-label': 'Pairing address' }), code = h('input', { placeholder: 'Six-digit code', inputMode: 'numeric', 'aria-label': 'Pairing code' });
  return [h('h1', null, 'Connect your headset'), h('p', null, d.message),
    h('ol', null, h('li', null, 'In the Meta Horizon phone app, open your headset\'s settings and turn on developer mode.'), h('li', null, 'Connect the headset to this computer with a USB cable.'), h('li', null, 'Put the headset on and accept "Allow USB debugging".')),
    h('h2', null, 'Or connect over Wi-Fi'), h('div', { className: 'row' }, ip, btn('Connect', () => act({ name: 'connect', address: ip.value }))),
    h('details', { style: 'margin-top:14px' }, h('summary', null, 'Pair with a code first'), h('div', { className: 'row', style: 'margin-top:8px' }, pair, code, btn('Pair', () => act({ name: 'pair', address: pair.value, code: code.value }))))];
}

// ---------- dialogs ----------
function loginDialog() {
  if (onHeadset()) return api('device/action', { name: 'login' });
  const token = h('input', { type: 'password', autocomplete: 'off', placeholder: 'Paste the oc_ac_at value', 'aria-label': 'Token' });
  dialog('Log in with Meta',
    h('p', null, 'Quest Rewind uses your own Meta login, so you can download versions of apps you own.'),
    h('ol', null,
      h('li', null, 'Log in at ', h('a', { href: 'https://secure.oculus.com/', target: '_blank', rel: 'noreferrer' }, 'secure.oculus.com'), '.'),
      h('li', null, 'On that page press ', h('code', null, 'F12'), ' and open the Application tab (Storage in Firefox), then Cookies.'),
      h('li', null, 'Copy the value of ', h('code', null, 'oc_ac_at'), ' and paste it here.')),
    h('label', { className: 'field' }, h('span', null, 'Token'), token),
    h('p', { className: 'muted small' }, 'Treat this token like a password. Never send it to anyone, including people who offer to help.'),
    h('div', { className: 'row' }, cancel(), btn('Log in', async () => {
      const r = await api('login', { token: token.value });
      closeDialog();
      toast(r.warning || 'Logged in as ' + r.name + '.');
      state = await api('state');
      render();
    }, 'primary')));
}

function downloadDialog(app, v) {
  if (!state.settings.loggedIn) return loginDialog();
  const dlc = check('Also download DLC you own', false);
  dialog('Download ' + app.name + ' ' + v.version,
    h('p', null, join('Build ' + v.versionCode, day(v.created * 1000), size(v.size))),
    v.available === false && h('p', { className: 'bad' }, 'Meta no longer lists this version, so the download may be refused.'),
    dlc.row,
    h('div', { className: 'row' }, cancel(), btn('Download', async () => { await api('download', { id: app.id, versionId: v.id, dlc: checkedNow(dlc) }); closeDialog(); go('downloads'); }, 'primary')));
}

async function installDialog(id) {
  const { builds } = await api('builds');
  const b = builds.find(x => x.id === id);
  if (!b) throw new Error('That build is no longer in your library.');
  if (!connected()) { go('headset'); throw new Error('Connect your headset first.'); }
  const now = (await api('device/apps')).find(a => a.package === b.package);
  const older = now && now.versionCode > b.versionCode;
  const backup = check('Back up the current version first', true), clean = check('Clean install: remove the app first, even if that is not needed', false), pin = check('Pin this version, and tell me if the headset updates it', true);
  const data = state.device.canData ? check('Keep data files (songs, mods, settings stored on shared storage)', true) : null;
  const warn = h('div', { className: 'note' });
  const update = () => {
    const removes = now && (older || checkedNow(clean));
    warn.hidden = !removes;
    warn.replaceChildren(h('strong', null, 'This removes the app first. '), 'Android only allows going back that way. Progress saved inside the app is deleted unless the game has cloud saves, and Quest Rewind cannot back that part up.', !checkedNow(backup) ? h('p', { className: 'bad' }, 'Without a backup, the current version cannot be put back if the install fails.') : '');
  };
  backup.input.onchange = clean.input.onchange = update;
  update();
  dialog('Install ' + b.name + ' ' + b.version,
    h('p', null, now ? 'Installed now: ' + now.version + ' (build ' + now.versionCode + '). New: build ' + b.versionCode + '.' : 'This app is not installed yet.'), warn,
    now && backup.row, data && data.row, now && !older && clean.row, pin.row,
    h('p', { className: 'muted small' }, 'To stop the store from updating it again, turn off automatic app updates in the headset\'s settings.'),
    h('div', { className: 'row' }, cancel(), btn(older ? 'Go back to this version' : 'Install', async () => { await api('build/install', { id, backup: checkedNow(backup), clean: checkedNow(clean), data: data ? checkedNow(data) : false, pin: checkedNow(pin) }); closeDialog(); state = await api('state'); go('downloads'); }, 'primary')));
}

function backupDialog(a) {
  const data = state.device.canData ? check('Include data files from shared storage', true) : null;
  dialog('Back up ' + (a.name || a.package), h('p', null, 'Saves the app and its game data to your library. Progress stored inside the app itself cannot be copied without root.'), data && data.row,
    h('div', { className: 'row' }, cancel(), btn('Back up', async () => { await api('device/backup', { package: a.package, data: data ? checkedNow(data) : false }); closeDialog(); go('downloads'); }, 'primary')));
}

function moreDialog(a) {
  const backup = check('Back it up before uninstalling', true);
  dialog(a.name || a.package,
    h('p', { className: 'muted' }, a.package),
    h('div', { className: 'row', style: 'justify-content:flex-start' }, btn('Start app', async () => { await api('device/launch', { package: a.package }); closeDialog(); }), a.pin && btn('Remove pin', async () => { await api('device/unpin', { package: a.package }); closeDialog(); render(); })),
    h('h2', { style: 'margin-top:24px' }, 'Uninstall'), h('p', null, 'This also deletes progress saved inside the app.'), backup.row,
    h('div', { className: 'row' }, cancel(), btn('Uninstall', async () => { await api('device/uninstall', { package: a.package, backup: checkedNow(backup) }); closeDialog(); go('downloads'); }, 'danger')));
}

function noteDialog(b) {
  const t = h('input', { value: b.note || '', maxLength: 500, 'aria-label': 'Note' });
  dialog('Note for ' + b.name + ' ' + b.version, h('label', { className: 'field' }, h('span', null, 'Note'), t), h('div', { className: 'row' }, cancel(), btn('Save', async () => { await api('build/note', { id: b.id, note: t.value }); closeDialog(); render(); }, 'primary')));
}

function deleteDialog(b) {
  dialog('Delete ' + b.name + ' ' + b.version + '?', h('p', null, 'This frees ' + size(b.size) + '. The app on your headset is not touched. Meta may not offer this version for download again.'),
    h('div', { className: 'row' }, cancel(), btn('Delete build', async () => { await api('build/delete', { id: b.id }); closeDialog(); render(); }, 'danger')));
}

window.addEventListener('hashchange', () => {
  if (location.hash.startsWith('#key=')) return location.reload();
  if ($('dialog').open) closeDialog();
  render();
});
render().then(poll);
