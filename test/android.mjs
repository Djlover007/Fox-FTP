// Bedient die installierte App auf einem Emulator und lässt sie mit echten Servern auf dem Rechner reden (dort 10.0.2.2).
// Aufruf: node test/android.mjs <typ>:<port>:<benutzer>:<passwort> ...
import { execFileSync } from 'node:child_process';
const ADB = process.env.ADB || 'adb', PKG = 'de.foxftp.app', S = Number(process.env.LANGSAM || 1);
const adb = (...a) => execFileSync(ADB, a, { encoding: 'utf8', maxBuffer: 1e8 }).trim();
const sleep = ms => new Promise(r => setTimeout(r, ms));
let bad = 0; const is = (n, ok) => { console.log((ok ? 'ok    ' : 'FEHLT ') + n); if (!ok) bad++; };
let pid = '';
for (let i = 0; i < 60 && !pid; i++) { try { pid = adb('shell', 'pidof', PKG); } catch { await sleep(1000); } }
adb('forward', 'tcp:9333', 'localabstract:webview_devtools_remote_' + pid);
let page;
for (let i = 0; i < 60 && !page; i++) { try { page = (await (await fetch('http://127.0.0.1:9333/json')).json()).find(p => p.type === 'page'); } catch { /* noch nicht da */ } if (!page) await sleep(1500); }
const ws = new WebSocket(page.webSocketDebuggerUrl); await new Promise(r => { ws.onopen = r; });
let n = 0; const wait = {};
ws.onmessage = m => { const d = JSON.parse(m.data); if (wait[d.id]) wait[d.id](d); };
const js = async (code) => {
  const id = ++n, p = new Promise(r => { wait[id] = r; });
  ws.send(JSON.stringify({ id, method: 'Runtime.evaluate', params: { expression: '(async()=>{' + code + '})()', awaitPromise: true, returnByValue: true } }));
  const d = await p; if (d.result.exceptionDetails) throw new Error(JSON.stringify(d.result.exceptionDetails.exception)); return d.result.result.value;
};
const until = async (code, sec) => { for (const end = Date.now() + sec * 1000 * S; Date.now() < end;) { const v = await js(code); if (v) return v; await sleep(700); } return null; };
is('App läuft, Android-Teil da', await until("return document.readyState==='complete'&&typeof P!=='undefined'&&!!P&&typeof P.list==='function'", 60));
for (const a of process.argv.slice(2)) {
  const [type, port, user, pass] = a.split(':'); console.log('== ' + a);
  try {
    await js(`sites=[{id:'t',type:'${type}',host:'10.0.2.2',port:${port},user:'${user}',pass:'${pass}',name:'Test',fp:''}];await saveSites();cur=null;go('srv');connect(sites[0])`);
    if (type !== 'ftp') { is('fragt nach Vertrauen', await until("return !!document.querySelector('.sheet.open [data-act=trust]')", 40)); await js("document.querySelector('[data-act=trust]').click()"); }
    is('verbunden, Ordner gelesen', await until("return !!cur&&!!items||(!busy&&document.querySelector('.sheet.open h3')?'!':'')", 60) === true);
    const r = await js(`const L=async p=>(await P.list({path:p})).items,h=path,d=join(h,'Prüf ordner');for(const x of await L(h))if(x.name==='Prüf ordner')await P.remove({path:d,dir:true});
      await P.mkdir({path:d});await P.mkdir({path:join(d,'a')});await P.rename({from:join(d,'a'),to:join(d,'b')});
      const n=(await L(d)).map(x=>x.name+x.dir).join();await P.remove({path:join(d,'b'),dir:true});return n+'|'+(await L(d)).length`);
    is('anlegen, umbenennen, löschen', r === 'btrue|0');
    // eine Datei vom Server laden: .profile gibt es bei jedem Linux-Benutzer
    await js("await P.clear();const x=items.find(i=>i.name==='gross.bin');await P.enqueue({jobs:[{up:false,dir:false,remote:join(path,x.name),name:x.name,size:x.size}]})");
    const j = await until("const j=(await P.transfers()).jobs[0];return j&&/ok|err|stop/.test(j.state)?j.state+' '+j.done+' '+j.err:''", 90); is('herunterladen: ' + j, j === 'ok 3000001 ');
    // dieselbe Datei aus Downloads wieder hochladen
    const uri = adb('shell', 'content', 'query', '--uri', 'content://media/external/downloads', '--projection', '_id:_display_name:_size:is_pending').split('\n').filter(l => l.includes('gross')).pop() || '';
    is('liegt in Downloads: ' + uri, /_size=3000001, is_pending=0/.test(uri));
    const id = (uri.match(/_id=(\d+)/) || [])[1];
    await js(`await P.clear();await P.enqueue({jobs:[{up:true,remote:join(path,'Prüf ordner/zurück.bin'),name:'zurück.bin',size:3000001,uri:'content://media/external/downloads/${id}'}]})`);
    const u = await until("const j=(await P.transfers()).jobs[0];return j&&/ok|err|stop/.test(j.state)?j.state+' '+j.done+' '+j.err:''", 90); is('hochladen: ' + u, u === 'ok 3000001 ');
    is('Größe auf dem Server', await js("return (await P.list({path:join(path,'Prüf ordner')})).items.find(x=>x.name==='zurück.bin').size") === 3000001);
    // ganzer Ordner
    await js("await P.clear();await P.enqueue({jobs:[{up:false,dir:true,remote:join(path,'Prüf ordner'),name:'Prüf ordner'}]})");
    const f = await until("const s=await P.transfers();return s.open===0&&s.total?s.jobs.map(j=>j.state+j.sub+'/'+j.name+j.err).join():''", 90); is('ganzer Ordner: ' + f, f === 'okPrüf ordner/zurück.bin');
    await js("await P.disconnect()");
  } catch (e) { is('Abbruch ' + e.message.slice(0, 400), false); }
}
is('Zugangsdaten nicht im Browser-Speicher', await js("return !JSON.stringify(localStorage).includes('geheim')"));
is('Dienst beendet', !/TransferService/.test(adb('shell', 'dumpsys', 'activity', 'services', PKG)));
ws.close(); process.exit(bad ? 1 : 0);
