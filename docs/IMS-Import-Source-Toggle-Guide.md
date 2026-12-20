# IMS: per-athlete import toggles (Intervals.icu / IMS Run Logger)

Goal: for each athlete in the IMS page you pick where new runs come from.

- **Intervals.icu ON/OFF** (what exists today)
- **IMS Run Logger ON/OFF** (new): runs recorded by the phone app arrive on the ClawBox and IMS pulls the newest ones in by itself

You turn Intervals.icu off, turn IMS Run Logger on, and it works the same way afterwards. The runs land in the same "To review" list and go through the same merge, review and auto-log steps.

Everything below is based on reading `IMS-HistoryView-Clawbox.html` (the copy you attached) and my own `server/` files. I could not reach your ClawBox, so none of this is tested against the live page. Spots I could not confirm are marked **TODO-VERIFY**.

---

## 1. How it works today (what I found in the page)

| Piece | Where (line numbers in your attached copy) | What it does |
|---|---|---|
| `ICU` / `icuCfg(sheet)` | ~10226-10228 | Settings kept in the browser (`localStorage` key `autocoach-icu`). One entry per athlete sheet, e.g. `"Athlete - Jacob"`: `{id, key, since, done[], pending[], log[]}` |
| `icuFetch(sheet, quiet)` | 10253 | Lists Intervals.icu runs, downloads each `.fit`, stores it with `fitStore.put(sheet+'\|'+aid, buf)`, pushes an item into `c.pending`, then does wellness, merge (`icuMergePending`), auto-log (`icuAutoLog`) |
| `icuFetchAll(quiet)` | 10536 | Runs `icuFetch` for every athlete with an ID and a key |
| Auto start | 4193 | A few seconds after the page loads: `if (ICU.auto && ...) icuFetchAll(true)` |
| `icuDone(sheet, aid, skipped)` | 10623 | Marks a run finished: adds the id to `c.done`, removes it from `c.pending`, deletes it from `fitStore` |
| `icuReview(sheet, aid)` | ~10560 | Opens a pending run with `importFit(new File([buf], name+'.fit'))` |
| Athlete tab UI | `icuPanelHtml` (~10630) and `wireIcu` (~10660) | The "Runs from Intervals.icu" panel: ID box, key box, Test connection, Fetch runs now |

The key fact that makes this easy: **everything after the download only needs two things**, a FIT file stored in `fitStore` under `sheet|id`, and a small item in `c.pending`:

```js
{ aid, date, name:'Run', km, min, avgHr, maxHr, at: Date.now(), fit: true }
```

So the Run Logger source does not need its own pipeline. It just has to create those two things. Merge, review, auto-log, "Logged" and "Skipped" then work unchanged.

---

## 2. The new setting

Add one value per athlete, stored in the existing `icuCfg` object so it is saved the same way:

```
c.source = 'intervals' | 'runlogger' | 'off'     (default 'intervals', so nothing changes until you flip it)
```

Rules:

1. `icuFetch` runs only when `c.source === 'intervals'`.
2. `runLoggerFetch` (new, section 4) runs only when `c.source === 'runlogger'`.
3. `'off'` runs neither. Manual "Fetch runs now" buttons still say why nothing happened.
4. **Only one athlete can own the phone** (the phone app sends to one inbox and does not say whose run it is). Turning Run Logger on for one athlete turns it off for the others (see `icuSetSource` below).
5. Nothing is deleted when you flip a toggle. `pending`, `done`, `since` and the log stay, so you can switch back and forth. Anything already fetched stays in "To review".

---

## 3. Edits to the IMS page

Always back up first:

```
cd /home/clawbox/IMS/IMS-Social
cp "IMS-HistoryView-Clawbox.html" "IMS-HistoryView-Clawbox (backup $(date +%Y-%m-%d_%H%M) before import toggle).html"
```

Mark every edit with a comment `// import-toggle-v1` so it is easy to find or remove.

### 3a. Default and helper (put right after `const icuCfg = ...`, line ~10228)

```js
// import-toggle-v1
const icuSourceOf = (sheet) => { const c = ICU.athletes[sheet]; return (c && c.source) || 'intervals'; };
function icuSetSource(sheet, src) {
  const c = icuCfg(sheet); c.source = src;
  if (src === 'runlogger') {                       // the phone belongs to one athlete only
    for (const [s, o] of Object.entries(ICU.athletes)) if (s !== sheet && o.source === 'runlogger') o.source = 'off';
    try { localStorage.setItem('imsPhoneAthlete', sheet); } catch (e) {}
  }
  c.log.unshift([Date.now(), 'Run source set to ' + src]); c.log = c.log.slice(0, 40);
  icuSave();
}
```

`icuSave()` must also keep the new field. Check its `JSON.stringify(...)` (line 10227): it saves `athletes` as a whole, so `source` is kept. **TODO-VERIFY** that by looking at the full line before relying on it.

### 3b. Make Intervals.icu respect the toggle

In `icuFetch` (line 10254), add one line right after the `if (!c.id || !key) return ...` line:

```js
if (icuSourceOf(sheet) !== 'intervals') return { runs: 0 };   // import-toggle-v1
```

`icuFetchAll` and the startup call (line 4193) both go through `icuFetch`, so this one line covers the automatic fetch and the button.

### 3c. The new fetch for the Run Logger (add next to `icuFetchAll`)

```js
// import-toggle-v1: bring in the newest runs the phone has sent to the ClawBox
async function runLoggerFetch(sheet, quiet) {
  const c = icuCfg(sheet);
  if (icuSourceOf(sheet) !== 'runlogger') return { runs: 0 };
  const H = { 'X-IMS': '1' };
  const r = await fetch('/__inbox/list', { headers: H, credentials: 'same-origin', cache: 'no-store' });
  if (!r.ok) throw new Error('phone inbox answered ' + r.status);
  const list = ((await r.json()).runs || []);
  let n = 0;
  for (const it of list) {                                   // it.name is "<something>.fit"
    const aid = 'rl-' + it.name;                             // one stable id per file
    if (c.done.includes(aid) || c.pending.some(p => p.aid === aid)) {
      // already handled in IMS: tell the server so it stops listing it
      if (c.done.includes(aid)) await fetch('/__inbox/done', { method: 'POST', headers: { ...H, 'Content-Type': 'application/json' }, credentials: 'same-origin', body: JSON.stringify({ name: it.name }) });
      continue;
    }
    const fr = await fetch('/__inbox/file/' + encodeURIComponent(it.name), { headers: H, credentials: 'same-origin', cache: 'no-store' });
    if (!fr.ok) continue;
    const buf = await fr.arrayBuffer();
    if (!isFitFile(buf)) continue;                           // never import something that is not a FIT
    const fit = FIT.parse(buf);
    const recs = (fit.records || []).filter(x => x.t != null);
    const secs = recs.length ? recs[recs.length - 1].t - recs[0].t : 0;
    const hrs = recs.map(x => x.hr).filter(v => v > 30);      // TODO-VERIFY: field names (t, hr, dist) match FIT.parse output
    const km = recs.length && recs[recs.length - 1].dist != null ? recs[recs.length - 1].dist / 1000 : null;
    const startIso = new Date((Date.UTC(1989, 11, 31) / 1000 + fit.start) * 1000).toISOString().slice(0, 19); // local-time handling: TODO-VERIFY
    const item = { aid, date: startIso, name: 'Run', km, min: secs / 60, avgHr: hrs.length ? hrs.reduce((a, b) => a + b, 0) / hrs.length : null, maxHr: hrs.length ? Math.max(...hrs) : null, at: Date.now(), fit: true, src: 'runlogger', file: it.name };
    await fitStore.put(sheet + '|' + aid, buf);
    c.pending.push(item); n++;
  }
  if (n) {
    try { const j = await icuMergePending(sheet); if (j) c.log.unshift([Date.now(), j + ' joined']); } catch (e) { console.warn('merge runs', e); }
    try { await icuAutoLog(sheet); } catch (e) { console.warn('auto log', e); }
  }
  c.last = Date.now(); c.log.unshift([Date.now(), `Run Logger: ${n} new run${n === 1 ? '' : 's'}`]); c.log = c.log.slice(0, 40); icuSave();
  return { runs: n, msg: n ? `${n} new run${n === 1 ? '' : 's'} from the phone.` : 'No new runs from the phone.' };
}
```

How the run is marked finished: `icuDone` already adds the id to `c.done` and deletes the stored FIT. Add **one line at the end of `icuDone`** so the server is told too:

```js
// import-toggle-v1 (inside icuDone, after the existing loop)
for (const id of ids) if (String(id).startsWith('rl-')) { try { await fetch('/__inbox/done', { method: 'POST', headers: { 'X-IMS': '1', 'Content-Type': 'application/json' }, credentials: 'same-origin', body: JSON.stringify({ name: String(id).slice(3) }) }); } catch (e) { /* the next check retries it */ } }
```

Order matters and is the safety rule from the build plan: the run is saved in the athlete data first, and only then does the server move the file to `inbox/runs/imported/`. If the page closes in between, the file is still in the inbox and the next check sees it in `c.done` and just tells the server. Nothing is lost and nothing is imported twice.

### 3d. Run it automatically

Extend `icuFetchAll` so one call handles both sources (it is already what the startup and your timer use):

```js
async function icuFetchAll(quiet) {
  const msgs = [];
  for (const sheet of Object.keys(ICU.athletes)) {
    const c = ICU.athletes[sheet], src = icuSourceOf(sheet);
    try {
      if (src === 'runlogger') { const r = await runLoggerFetch(sheet, quiet); if (r.msg && (r.runs || !quiet)) msgs.push(sheet.replace(/^Athlete - /, '') + ': ' + r.msg); }
      else if (src === 'intervals' && c.id && (c.key || ICU.coachKey)) { const r = await icuFetch(sheet, quiet); if (r.msg && (r.runs || !quiet)) msgs.push(r.msg); }
    } catch (e) { msgs.push(sheet.replace(/^Athlete - /, '') + ': ' + e.message); }
  }
  return msgs;
}
```

Then fix the startup condition at line 4193. It currently only starts if an Intervals key exists, which would stop Run Logger from ever starting. Change the `if` part to:

```js
if (ICU.auto && (ICU.coachKey || Object.values(ICU.athletes).some(a => a.key || a.source === 'runlogger')))
```

and add a repeat so new runs show up without reloading the page (put it right after that line):

```js
setInterval(async () => { if (!ICU.auto || document.body.dataset.busy) return; const m = await icuFetchAll(true); if (m.length) { alertLine(m.join(' ')); render(); } }, 5 * 60 * 1000);  // import-toggle-v1
```

(The 5 minutes matches the phone app's own 15-minute sync, so a run shows up within about 20 minutes of getting home. Pressing the button in 3e is instant.)

### 3e. The toggle in the Athlete tab

In `icuPanelHtml`, put this just above the `icu-grid` div (line ~10636), inside the same `<section>`:

```html
<div class="field" style="margin:6px 0 10px">
  <b>Where this athlete's new runs come from</b><br>
  <label style="margin-right:14px"><input type="radio" name="icu-src" value="intervals" ${icuSourceOf(sheet) === 'intervals' ? 'checked' : ''}> Intervals.icu</label>
  <label style="margin-right:14px"><input type="radio" name="icu-src" value="runlogger" ${icuSourceOf(sheet) === 'runlogger' ? 'checked' : ''}> IMS Run Logger (phone app)</label>
  <label><input type="radio" name="icu-src" value="off" ${icuSourceOf(sheet) === 'off' ? 'checked' : ''}> Off</label>
  <div class="small muted" id="icu-src-note"></div>
</div>
```

In `wireIcu` (line ~10660), add:

```js
root.querySelectorAll('input[name="icu-src"]').forEach(r => r.onchange = (e) => {   // import-toggle-v1
  icuSetSource(sheet, e.target.value);
  const note = $('icu-src-note'); if (note) note.textContent = e.target.value === 'runlogger' ? 'Runs sent from the phone app are imported here. Intervals.icu is paused for this athlete.' : e.target.value === 'intervals' ? 'Runs come from Intervals.icu. The phone inbox is ignored.' : 'No automatic import.';
  render();
});
```

Also make the "Fetch runs now" button (`$('icu-fetch').onclick`, line 10683) call the right thing:

```js
$('icu-fetch').onclick = async () => { busy('Fetching'); try { const r = icuSourceOf(sheet) === 'runlogger' ? await runLoggerFetch(sheet) : await icuFetch(sheet); idle(); alertLine(r.msg || 'Nothing new.'); } catch (e) { idle(); alertLine('Could not fetch: ' + e.message); } render(); };
```

(Keep the existing error text you already have on that line if it is different. I only saw its start.)

### 3f. Show the phone app's address and PIN in IMS

So you never have to hunt for them, IMS shows exactly what to type into the phone app's Settings. The page asks the server (`GET /__inbox/phone-setup`, behind the normal PIN gate) every time; the PIN is **never written into the HTML file**.

Add a small block at the top of the Run Logger choice in `icuPanelHtml` (right after the radio buttons from 3e):

```html
<div class="small" id="icu-phone-setup" style="margin:6px 0 10px"><button class="btn" id="icu-phone-show" data-input="1">Show phone app settings</button></div>
```

and in `wireIcu`:

```js
$('icu-phone-show').onclick = async () => {   // import-toggle-v1
  const box = $('icu-phone-setup');
  try {
    const r = await fetch('/__inbox/phone-setup', { headers: { 'X-IMS': '1' }, credentials: 'same-origin', cache: 'no-store' });
    if (!r.ok) throw new Error('server answered ' + r.status);
    const j = await r.json();
    box.innerHTML = '<b>Type these into IMS Run Logger on the phone: Settings</b><br>'
      + 'Server address: <code>' + esc(j.address) + '</code><br>'
      + (j.pin ? 'PIN: <code>' + esc(j.pin) + '</code>' : 'PIN: the same PIN you use to open IMS (the server cannot display it)')
      + '<br><span class="muted">Phone must be on the home Wi-Fi. Hide this screen when you are done.</span> <button class="btn" id="icu-phone-hide">Hide</button>';
    $('icu-phone-hide').onclick = () => { box.innerHTML = '<button class="btn" id="icu-phone-show" data-input="1">Show phone app settings</button>'; wireIcu(root, sheet); };
  } catch (e) { box.textContent = 'Could not read the phone settings: ' + e.message; }
};
```

Rules for whoever applies this (the ClawBox agent): do not type, copy or store the PIN anywhere except the server's existing setting; do not print it in logs or chat. The phone app keeps it only in its own Settings.

### 3g. Check the page after editing

The page is one huge file, so check only what you changed:

```
# pull the script blocks out and syntax-check them
python3 - <<'EOF'
import re
s=open('IMS-HistoryView-Clawbox.html',encoding='utf-8').read()
for i,m in enumerate(re.finditer(r'<script(?![^>]*src)[^>]*>(.*?)</script>',s,re.S)):
    open(f'/tmp/blk{i}.js','w',encoding='utf-8').write(m.group(1))
EOF
for f in /tmp/blk*.js; do node --check $f || echo "BAD $f"; done
```

---

## 4. Server side (the phone inbox)

This part is already written in the repo under `server/`; the ClawBox just has not been patched yet. Follow `server/SERVER-PATCH.md` exactly:

1. Back up `ims-server.py`.
2. Copy `phone_inbox.py` next to it (it is attached with this guide; the same file is `server/phone_inbox.py` in the GitHub repo).
3. Add `import phone_inbox` and the one line in each of `do_GET`, `do_PUT`, `do_POST` right after the PIN gate check.
4. In the `PhoneInbox(...)` line, pass `setup_info=` as in `SERVER-PATCH.md` step 2 (address plus the server's own PIN variable, read at request time).
5. `python3 -m py_compile ims-server.py`, restart the IMS service.
6. Test: a `PUT` without your cookie must return **401**, and `GET /__inbox/phone-setup` without the cookie must also return **401**.

What the server gives IMS:

| Call | Used by | Purpose |
|---|---|---|
| `PUT /__inbox/runs/<name>` | phone app | stores the `.fit` (and `.raw.jsonl`), checks SHA-256, never overwrites |
| `GET /__inbox/list` | IMS page | newest first list of `.fit` files not yet imported |
| `GET /__inbox/file/<name>` | IMS page | the bytes |
| `GET /__inbox/phone-setup` | IMS page | gives the server address and PIN to show in 3f |
| `POST /__inbox/done` | IMS page | moves the file (and its `.raw.jsonl`) into `inbox/runs/imported/` |

**Do not also paste `server/ims-page-snippet.js` into the page.** That older snippet was a stand-in that imported straight into the open athlete. This guide replaces it: it does the same job through the page's own pending/review path and respects the per-athlete toggle. If you already pasted it, remove it, otherwise both would import the same run.

---

## 5. The phone app side

Nothing new to build. The IMS Run Logger app already uploads each finished run to the ClawBox when it is on your home Wi-Fi.

1. App → Settings: type the server address and PIN that IMS shows under "Show phone app settings" (section 3f). Type the PIN only there, never anywhere else.
2. Keep sync on. It runs about every 15 minutes while you are home and also right after a run.
3. **Sending from the phone on demand:** open Runs and press the sync button (or "Upload now"). **TODO-VERIFY** the exact button name on your build; it is whatever the Settings/Runs screen calls the manual sync.
4. The app uploads the `.fit` and the `.raw.jsonl`. IMS imports only the `.fit`; the `.raw.jsonl` stays in the inbox/imported folder as the safety copy.

Which athlete does a phone run go to? **The one with Run Logger ON** (section 2, rule 4). If you coach other people, leave them on Intervals.icu; only your own athlete is set to Run Logger.

---

## 6. Switching over (what you do day to day)

1. Open the athlete in IMS, Athlete tab.
2. Choose **IMS Run Logger (phone app)**. Intervals.icu stops for that athlete.
3. Finish a run, get home, let the phone sync (or press sync).
4. In IMS, the run appears under "To review" within about 5 minutes, or press **Fetch runs now** for instant.
5. To go back: choose **Intervals.icu**. Run Logger runs not yet fetched wait safely in the inbox until you switch again.

Note: Intervals.icu also supplies morning numbers (resting HR, HRV, sleep, weight) and the 30-day averages from its wellness feed. With Intervals.icu off those stop updating. The run-based averages (`icuAverages`) use `c.history` from Intervals.icu too. If you want to keep those, either leave Intervals.icu on and just stop the double import (use "Skip" on duplicates), or tell me and I will add a "wellness only" option. **TODO-VERIFY** which parts of `icuAverages` need Intervals.icu data.

---

## 7. Testing without risking real data

1. Back up the page and `ims-server.py` (sections 0 in each guide).
2. Server first. Run `IMS_PORT=8799 python3 test_phone_inbox.py` on a spare port. Then PUT one real `.fit` from the phone and check `GET /__inbox/list` in a browser shows it.
3. Page second. Use a test athlete, not Jacob. Set it to Run Logger, press Fetch runs now, confirm the run shows in "To review" and opens with the normal review screen.
4. Press Log/Skip. Confirm the file moved to `inbox/runs/imported/` and that pressing Fetch again says "No new runs".
5. Switch the test athlete to Intervals.icu and confirm the phone runs are ignored and Intervals.icu fetches normally.
6. Only then set your own athlete.

## 8. Rollback

- Page: restore the backup copy of the HTML (all edits are tagged `import-toggle-v1`).
- Server: restore `ims-server.py.bak-before-inbox-*` and restart. Files in `inbox/` are untouched and can be deleted by hand.
- Athlete data is never written by the inbox code, only by the page's normal review/log steps.

## 9. Things I could not confirm (all TODO-VERIFY)

1. FIT field names from `FIT.parse` (`t`, `hr`, `dist`, `start`) in the run summary in 3c. Open the browser console and run `FIT.parse(buf).records[0]` on any FIT to see the real names, then adjust.
2. Time zone of the run date in `item.date` (Intervals.icu gives local time; the FIT stores UTC plus the page's `tzOffset`).
3. The full text of `icuSave` (does it keep every `athletes` field?).
4. Which Intervals.icu features you still need with it turned off (wellness, averages).
5. Whether your PIN gate sets a cookie that the page's `fetch(..., credentials:'same-origin')` sends to `/__inbox/*` (it does for the other `/__fs` calls, so it should).
6. Name of the phone app's manual sync button.
