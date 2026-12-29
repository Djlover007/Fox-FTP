// Klickt die Oberfläche durch. Der Android-Teil ist nachgebaut (Server im Speicher). Aufruf: node test/oberflaeche.js [Bilder-Ordner]
const { chromium } = require('playwright'), path = require('path');
const out = process.argv[2]; let bad = 0;
const is = (n, ok) => { console.log((ok ? 'ok    ' : 'FEHLT ') + n); if (!ok) bad++; };
function mock() {
  const L = {}, sec = JSON.parse(sessionStorage.sec || '{}'), now = Date.now(); let site, id = 1, jobs = [];
  const F = (name, size, d) => ({ name, dir: size == null, link: false, size: size == null ? -1 : size, time: now - (d || 1) * 864e5 });
  const fs = { '/': [F('httpdocs'), F('backup', null, 40), F('.htaccess', 312), { ...F('aktuell'), dir: false, link: true }], '/httpdocs': [F('bilder'), F('index.html', 18240, 0), F('datei10.txt', 900), F('datei2.txt', 1200), F('<img src=x onerror=alert(1)>.txt', 5), F('Urlaubsvideo.mp4', 734003200, 3)], '/httpdocs/bilder': [], '/backup': [] };
  for (let i = 0; i < 450; i++) fs['/backup'].push(F('sicherung-' + i + '.zip', i * 1e6));
  const emit = (e, d) => (L[e] || []).forEach(f => f(d));
  const st = () => ({ jobs: jobs.slice(), open: jobs.filter(j => /wait|run/.test(j.state)).length, ok: jobs.filter(j => j.state === 'ok').length, err: jobs.filter(j => j.state === 'err').length, total: jobs.length });
  const sp = p => { const i = p.lastIndexOf('/'); return [p.slice(0, i) || '/', p.slice(i + 1)]; };
  window.T = { fs, emit, calls: [], pick: [], st: () => jobs, back: () => emit('back', {}) };
  const Ftp = {
    addListener: (e, f) => { (L[e] = L[e] || []).push(f); },
    secGet: async o => ({ has: o.key in sec, value: sec[o.key] }), secSet: async o => { sec[o.key] = o.value; sessionStorage.sec = JSON.stringify(sec); },
    connect: async o => { T.calls.push(['connect', o]); await new Promise(r => setTimeout(r, 60)); if (o.pass !== 'geheim') throw new Error('Anmeldung abgelehnt: Login incorrect.'); if (o.type !== 'ftp' && o.fp !== (T.fp || 'AA:BB')) return { trust: T.fp || 'AA:BB' }; site = o; return { home: '/' }; },
    disconnect: async () => { site = null; }, leave: async () => { T.left = 1; },
    list: async o => { await new Promise(r => setTimeout(r, 20)); const l = fs[o.path]; if (!l) throw new Error('Ordner lässt sich nicht öffnen: No such file'); return { items: l.map(x => ({ ...x })) }; },
    mkdir: async o => { const [d, n] = sp(o.path); fs[d].push(F(n)); fs[o.path] = []; },
    rename: async o => { const [d, n] = sp(o.from); fs[d].find(x => x.name === n).name = sp(o.to)[1]; },
    remove: async o => { T.calls.push(['remove', o]); const [d, n] = sp(o.path); if (n === 'index.html') throw new Error('Löschen abgelehnt: Permission denied'); fs[d] = fs[d].filter(x => x.name !== n); },
    pick: async () => ({ files: T.pick }), getShared: async () => { const f = T.shared || []; T.shared = []; return { files: f }; },
    enqueue: async o => { T.calls.push(['enqueue', o.jobs]); o.jobs.forEach(j => jobs.push({ ...j, id: id++, sub: '', state: 'wait', err: '', done: 0, speed: 0, host: site.host })); emit('transfers', st()); },
    transfers: async () => st(), cancel: async o => { jobs.forEach(j => { if ((!o.id || j.id === o.id) && /wait|run/.test(j.state)) j.state = 'stop'; }); emit('transfers', st()); },
    retry: async () => { jobs.forEach(j => { if (j.state === 'err') j.state = 'wait'; }); emit('transfers', st()); }, clear: async () => { jobs = jobs.filter(j => /wait|run/.test(j.state)); emit('transfers', st()); },
    open: async o => { T.calls.push(['open', o]); }
  };
  T.push = () => emit('transfers', st());
  window.Capacitor = { isNativePlatform: () => true, Plugins: { Ftp, Updater: { info: async () => ({ versionCode: 1, versionName: '1.1' }), addListener() {} } } };
}
(async () => {
  const b = await chromium.launch(), c = await b.newContext({ viewport: { width: 390, height: 800 }, deviceScaleFactor: 1, colorScheme: 'light' });
  await c.addInitScript(mock);
  await c.route(/^https?:/, r => r.abort());
  const p = await c.newPage(), errs = [];
  p.setDefaultTimeout(4000);
  p.on('pageerror', e => errs.push(e.message)); p.on('dialog', d => { errs.push('Dialog! ' + d.message()); d.dismiss(); });
  const shot = async n => { if (out) { await p.waitForTimeout(350); await p.screenshot({ path: path.join(out, n + '.png') }); } };
  const act = (a, i) => p.locator('[data-act="' + a + '"]').nth(i || 0).click();
  const has = t => p.getByText(t, { exact: false }).first().waitFor().then(() => true, () => false);
  const shut = () => p.waitForFunction(() => !document.querySelector('#sheet').classList.contains('open'));
  const calls = n => p.evaluate(n => T.calls.filter(x => x[0] === n).map(x => x[1]), n);
  await p.goto('file://' + path.join(__dirname, '..', 'index.html'));
  await p.waitForSelector('#splash.hide', { state: 'attached' }); await p.waitForTimeout(600);
  await shot('1-leer');
  await act('new'); await act('savego'); is('leere Adresse wird abgelehnt', await has('Trage die Adresse'));
  await p.fill('#eHost', 'sftp://max:falsch@nas.local:2222/httpdocs'); await p.fill('#eName', 'Mein NAS'); await shot('2-neu');
  await act('savego'); is('falsches Passwort wird erklärt', await has('Login incorrect')); await shot('3-fehler');
  const k = (await calls('connect'))[0]; is('Adresse zerlegt', k.type === 'sftp' && k.user === 'max' && k.host === 'nas.local' && k.port === 2222);
  await act('editid'); await p.fill('#ePass', 'geheim'); await act('savego');
  is('fragt nach Vertrauen', await has('Diesem Server vertrauen?')); await shot('4-vertrauen'); await act('trust');
  is('öffnet Startordner', await has('index.html')); await shot('5-dateien');
  const names = await p.locator('#fl .pc b').allTextContents();
  is('Ordner zuerst, Zahlen richtig sortiert', names.indexOf('bilder') === 1 && names.indexOf('datei2.txt') < names.indexOf('datei10.txt'));
  is('HTML im Dateinamen bleibt Text', names.some(n => n.startsWith('<img')));
  await p.locator('[data-act="item"]', { hasText: 'Urlaubsvideo' }).click(); await shot('6-datei'); await act('down1');
  is('Download eingereiht', (await calls('enqueue'))[0][0].remote === '/httpdocs/Urlaubsvideo.mp4');
  await p.evaluate(() => { T.pick = [{ uri: 'content://a/1', name: 'index.html', size: 5 }, { uri: 'content://a/2', name: 'neu.jpg', size: 7 }, { uri: 'content://a/3', name: 'neu.jpg', size: 8 }]; });
  await shut(); await act('up'); is('Warnt vor Überschreiben', await has('gibt es schon')); await shot('7-doppelt');
  await p.locator('[data-m="both"]').click(); await shut();
  is('Beide behalten', (await calls('enqueue'))[1].map(j => j.name).join() === 'index (1).html,neu.jpg,neu (1).jpg');
  await act('up'); await p.locator('[data-m="over"]').click(); await shut(); is('Überschreiben', (await calls('enqueue'))[2].map(j => j.name).join() === 'index.html,neu.jpg,neu (1).jpg');
  await act('up'); await p.locator('[data-m="skip"]').click(); await shut(); is('Nur neue', (await calls('enqueue'))[3].map(j => j.name).join() === 'neu.jpg,neu (1).jpg');
  await act('mkdir'); await p.fill('#nm', 'a/b'); await act('mkgo'); is('Schrägstrich abgelehnt', await has('Schrägstriche')); await p.fill('#nm', 'neuer ordner'); await p.press('#nm', 'Enter'); await shut(); is('Ordner angelegt', await p.locator('#fl b', { hasText: 'neuer ordner' }).waitFor().then(() => true, () => false));
  await p.locator('[data-act="menu"][data-n="datei2.txt"]').click(); await act('ren'); await p.fill('#nm', 'zwei.txt'); await act('rengo'); await shut(); is('Umbenannt', await p.locator('#fl b', { hasText: 'zwei.txt' }).waitFor().then(() => true, () => false));
  await act('more'); await act('selstart'); await shut(); await p.locator('[data-n="zwei.txt"]').click(); await p.locator('[data-n="datei10.txt"]').click(); await shot('8-auswahl');
  await act('seldel'); is('fragt vor dem Löschen', await has('2 Einträge löschen?')); await shot('9-loeschen'); is('noch nichts gelöscht', !(await calls('remove')).length); await act('delgo'); await shut(); await p.waitForTimeout(150);
  is('gelöscht', (await calls('remove')).length === 2 && !(await p.locator('[data-n="zwei.txt"]').count()));
  await p.locator('[data-act="menu"][data-n="index.html"]').click(); await act('del1'); await act('delgo'); is('Fehler beim Löschen sichtbar', await has('Permission denied'));
  await p.evaluate(() => { const j = T.st(); Object.assign(j[0], { state: 'run', done: 3.1e8, speed: 5.2e6 }); Object.assign(j[1], { state: 'ok' }); Object.assign(j[2], { state: 'err', err: 'Server nimmt die Datei nicht an: Disk full' }); j[3].state = 'stop'; T.push(); });
  await p.locator('[data-tab="tr"]').click(); is('Fortschritt', await has('42 %')); await shot('10-uebertragung');
  await p.evaluate(() => { const j = T.st(); Object.assign(j[0], { state: 'ok', canOpen: true }); T.push(); }); await act('tropen'); is('fertige Datei öffnen', (await calls('open')).length === 1);
  await act('trstop'); await act('trclear'); is('Liste leer', await has('Keine Übertragungen'));
  await p.locator('[data-tab="files"]').click(); await p.evaluate(() => T.back()); is('Zurück geht einen Ordner hoch', await p.locator('[data-n="backup"]').first().waitFor().then(() => true, () => false));
  is('versteckte Dateien verborgen', !(await p.locator('[data-n=".htaccess"]').count()));
  await p.locator('[data-n="backup"]').first().click(); await p.waitForSelector('#q'); await p.fill('#q', '449'); is('Suche', (await p.locator('#fl .pc').count()) === 1 && await p.evaluate(() => document.activeElement.id === 'q'));
  await p.evaluate(() => { T.shared = [{ uri: 'content://a/9', name: 'foto.jpg', size: 9 }]; T.emit('shared', {}); }); is('geteilte Datei angeboten', await has('1 Datei zum Hochladen bereit')); await shot('11-geteilt');
  await act('upshared'); await p.waitForTimeout(100); is('geteilt hochgeladen', (await calls('enqueue')).pop()[0].remote === '/backup/foto.jpg');
  for (let i = 0; i < 4; i++) { await p.evaluate(() => T.back()); await p.waitForTimeout(80); } is('Zurück verlässt am Ende die App', await p.evaluate(() => !!T.left));
  await p.reload(); await p.waitForSelector('.pc'); is('Server bleibt gespeichert, Schlüssel nicht im Browser', await p.evaluate(() => !JSON.stringify(localStorage).includes('geheim')));
  await p.waitForTimeout(1300); await p.evaluate(() => { T.fp = 'CC:DD'; }); await act('conn'); is('Warnung bei neuem Fingerabdruck', await has('Der Server hat sich geändert')); await shot('12-warnung'); await act('close'); await shut();
  await act('settings'); await shot('13-einstellungen'); await p.evaluate(() => T.back()); await shut();
  is('keine seitliche Überbreite', await p.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await p.emulateMedia({ colorScheme: 'dark' }); await shot('14-dunkel');
  is('keine Skriptfehler ' + errs.join(' | '), !errs.length);
  await b.close(); process.exit(bad ? 1 : 0);
})().catch(e => { console.error('ABBRUCH', e.message); process.exit(1); });
