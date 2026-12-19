/* phone-inbox-v1  -- paste as its own <script> block near the end of IMS-HistoryView-Clawbox.html
 *
 * What it does: when the page is served from the ClawBox (not file://), it asks the server every 5 minutes
 * whether the phone has sent new runs, imports each .fit into the loaded athlete through the page's normal FIT path,
 * saves the athlete the normal way, and only then tells the server the run is done.
 *
 * TODO-VERIFY: the four functions in ADAPTER below are the only places that touch the existing page code.
 * They follow the plan (analyzeFit(buf, fileName) -> fitObj, importFit(file, fitObj), wireFitDrop near line 4997)
 * but I have not seen the page. Connect them to the real names before relying on this.
 */
(function () {
  'use strict';
  if (location.protocol === 'file:') return;           // only when served from the box

  var ADAPTER = {
    // the athlete that is open right now (object with at least a .name), or null
    loadedAthlete: function () { return window.currentAthlete || null; },
    // the athlete phone runs belong to (set once in IMS settings; default Jacob)
    phoneAthleteName: function () { try { return localStorage.getItem('imsPhoneAthlete') || 'Jacob'; } catch (e) { return 'Jacob'; } },
    // decode a FIT buffer the same way a dropped file is decoded
    analyzeFit: function (buf, fileName) { return analyzeFit(buf, fileName); },
    // add the decoded run to the loaded athlete (same call wireFitDrop makes)
    importFit: function (file, fitObj) { return importFit(file, fitObj); },
    // save the athlete the normal way; must return (or resolve) only when saved
    saveAthlete: function () { return window.saveAthlete ? window.saveAthlete() : Promise.reject(new Error('saveAthlete not connected')); }
  };

  var busy = false;
  var HDR = { 'X-IMS': '1' };

  function banner(text) {
    var el = document.getElementById('phoneInboxBanner');
    if (!text) { if (el) el.remove(); return; }
    if (!el) {
      el = document.createElement('div');
      el.id = 'phoneInboxBanner';
      el.style.cssText = 'position:fixed;left:12px;bottom:12px;z-index:99999;background:#fff;border:2px solid #000;padding:8px 12px;font:16px sans-serif;max-width:60ch';
      el.onclick = function () { el.remove(); };
      document.body.appendChild(el);
    }
    el.textContent = text;
  }

  async function check() {
    if (busy) return;
    busy = true;
    try {
      var r = await fetch('/__inbox/list', { headers: HDR, credentials: 'same-origin', cache: 'no-store' });
      if (!r.ok) return;
      var runs = (await r.json()).runs || [];
      if (!runs.length) return;
      var a = ADAPTER.loadedAthlete();
      if (!a) { banner(runs.length + ' run(s) from the phone are waiting \u2014 open the athlete'); return; }
      var want = ADAPTER.phoneAthleteName();
      if (a.name && want && a.name !== want) { banner(runs.length + ' run(s) from the phone are waiting for ' + want + ' \u2014 open that athlete'); return; }

      var imported = [];
      for (var i = 0; i < runs.length; i++) {
        var name = runs[i].name;
        try {
          var fr = await fetch('/__inbox/file/' + encodeURIComponent(name), { headers: HDR, credentials: 'same-origin', cache: 'no-store' });
          if (!fr.ok) continue;
          var buf = await fr.arrayBuffer();
          var file = new File([buf], name, { type: 'application/octet-stream' });
          var fitObj = await ADAPTER.analyzeFit(buf, name);
          await ADAPTER.importFit(file, fitObj);
          imported.push(name);
        } catch (e) { console.warn('phone-inbox: could not import', name, e); }
      }
      if (!imported.length) return;
      await ADAPTER.saveAthlete();                      // saved first ...
      for (var j = 0; j < imported.length; j++) {       // ... then the server is told
        await fetch('/__inbox/done', { method: 'POST', headers: Object.assign({ 'Content-Type': 'application/json' }, HDR), credentials: 'same-origin', body: JSON.stringify({ name: imported[j] }) });
      }
      banner(imported.length + ' new run' + (imported.length === 1 ? '' : 's') + ' from the phone imported');
      setTimeout(function () { banner(''); }, 15000);
    } catch (e) {
      console.warn('phone-inbox: check failed', e);
    } finally { busy = false; }
  }

  window.phoneInboxCheck = check;                        // call this when an athlete is opened
  setTimeout(check, 3000);
  setInterval(check, 5 * 60 * 1000);
})();
