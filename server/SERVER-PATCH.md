# Server and IMS page changes (ClawBox) — phone-inbox-v1

I could not reach the ClawBox from where this was built, so I have **not edited** `ims-server.py` or the IMS page.
Everything new is in two small files here; the edit to the real files is a few lines. Do the steps in order.

## 0. Back up first
```
cd /home/clawbox/IMS/IMS-Social
cp ims-server.py ims-server.py.bak-before-inbox-$(date +%Y-%m-%d)
cp "IMS-HistoryView-Clawbox.html" "IMS-HistoryView-Clawbox (backup $(date +%Y-%m-%d_%H%M) before phone inbox).html"
```

## 1. Server
1. Copy `phone_inbox.py` to `/home/clawbox/IMS/IMS-Social/`.
2. In `ims-server.py` add, near the other imports (mark with `# phone-inbox-v1`):
   ```python
   import phone_inbox  # phone-inbox-v1
   PHONE_INBOX = phone_inbox.PhoneInbox(os.path.dirname(os.path.abspath(__file__)),
       setup_info=lambda: {'address': 'http://192.168.1.190:8765', 'pin': <THE SERVER'S OWN PIN VARIABLE>})  # phone-inbox-v1
   ```
   Replace `<THE SERVER'S OWN PIN VARIABLE>` with whatever `_gate()` already compares the typed PIN against (read it at request time).
   Never paste the PIN's value into this file, the page, or any note. If the server only keeps a hash of the PIN and cannot give the real one, use `''`:
   the IMS page then shows the address and tells you to type the PIN you already use to open IMS.
   This powers `GET /__inbox/phone-setup`, which sits behind the same PIN gate as everything else.
3. In each of `do_GET`, `do_PUT`, `do_POST`, **right after the existing `_gate()` check passes** and before the other routing, add one line (use the method name that matches):
   ```python
   if phone_inbox.handle(self, PHONE_INBOX, 'PUT'): return  # phone-inbox-v1
   ```
   If the server has no `do_PUT` yet, add one that runs `_gate()` and then this line (and sends 404 otherwise).
   `handle()` only answers paths that start with `/__inbox/`, so every other URL behaves exactly as before.
4. Check and restart:
   ```
   python3 -m py_compile ims-server.py
   systemctl --user restart <your IMS service name>
   ```
5. Test on a spare port, without touching the live server: `IMS_PORT=8799 python3 test_phone_inbox.py` (uses a stand-in for the PIN gate, so it tests the endpoints, not your real gate).
   Then try it for real once with curl using your cookie: a PUT without the cookie must give 401.

## 2. IMS page
1. Paste `ims-page-snippet.js` into its own `<script>` block near the end of `IMS-HistoryView-Clawbox.html`.
2. Open the `ADAPTER` section at the top of the snippet and connect the four functions to the page's real ones
   (`analyzeFit`, `importFit`, how the page saves an athlete, and how it knows which athlete is open). The plan names `analyzeFit(buf, fileName)` and `importFit(file, fitObj)` and says to copy what `wireFitDrop` does (around line 4997).
3. After editing: extract the script blocks you changed and run `node --check` on them.
4. If your page opens athletes through a function, add `window.phoneInboxCheck && window.phoneInboxCheck();` at the end of it so waiting runs are imported as soon as an athlete is opened.

## What the server guarantees
- Only `.fit` and `.raw.jsonl` files with a safe name (no slashes, no leading dot, max 100 characters) are accepted.
- The upload is checked against the SHA-256 the phone sends, written to a temp file, flushed, then renamed. A cut-off upload leaves nothing behind.
- Same name and same content (here or already in `imported/`) → "duplicate", nothing stored.
- Same name, different content → saved as `name (2).fit`, `name (3).fit`, … Nothing is ever overwritten.
- Athlete files are never touched by this code.
