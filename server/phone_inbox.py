# phone-inbox-v1
"""
Phone inbox for IMS: receives run files from the IMS Run Logger app and hands them to the IMS page.

This is a self-contained module so the ClawBox change to ims-server.py stays tiny (see SERVER-PATCH.md).
It never touches athlete data: files only ever land in IMS-Social/inbox/runs/. The IMS page does the importing.

Endpoints (the caller must have passed the existing PIN gate first):
  PUT  /__inbox/runs/<name>   store a run file (needs header X-IMS: 1 and X-IMS-Sha256)
  GET  /__inbox/list          JSON list of .fit runs not yet imported
  GET  /__inbox/file/<name>   the bytes of one file
  POST /__inbox/done          body {"name": "<file>.fit"}: move it (and its .raw.jsonl) to inbox/runs/imported/
  GET  /__inbox/phone-setup   {"address": "...", "pin": "..."}: what to type into the phone app's Settings
                              (only answers if the server passed a setup_info function; the IMS page shows it)
"""
import hashlib
import json
import os
import re
import tempfile
import threading
import time
from urllib.parse import unquote

NAME_RE = re.compile(r'^[\w .()-]{1,100}\.(fit|raw\.jsonl)$')
MAX_BYTES = 200 * 1024 * 1024
CHUNK = 64 * 1024
PREFIX = '/__inbox/'


def _stem_ext(name):
    for ext in ('.raw.jsonl', '.fit'):
        if name.endswith(ext):
            return name[:-len(ext)], ext
    raise ValueError('bad extension')


def valid_name(name):
    return bool(NAME_RE.match(name)) and not name.startswith('.') and '/' not in name and '\\' not in name


def _sha256_file(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        while True:
            b = f.read(CHUNK)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


class PhoneInbox:
    def __init__(self, social_dir, setup_info=None):
        # setup_info: optional function returning {'address': 'http://192.168.1.190:8765', 'pin': '<the IMS PIN>'}.
        # The PIN is read from the server's own setting at request time; it is never written into any file here.
        self.setup_info = setup_info
        self.runs = os.path.join(social_dir, 'inbox', 'runs')
        self.imported = os.path.join(self.runs, 'imported')
        os.makedirs(self.imported, exist_ok=True)
        self._lock = threading.Lock()

    # ---------------------------------------------------------------- storage operations (no HTTP in here)
    def store(self, name, stream, length, expected_sha):
        """Returns (status, body dict or None). Never overwrites an existing file."""
        if not valid_name(name):
            return 400, {'error': 'bad file name'}
        if length is None:
            return 411, {'error': 'length required'}
        if length > MAX_BYTES:
            return 413, {'error': 'file too large'}
        if not re.fullmatch(r'[0-9a-fA-F]{64}', expected_sha or ''):
            return 400, {'error': 'X-IMS-Sha256 missing or malformed'}
        expected_sha = expected_sha.lower()
        fd, tmp = tempfile.mkstemp(prefix='.tmp-', dir=self.runs)
        try:
            h = hashlib.sha256()
            left = length
            with os.fdopen(fd, 'wb') as out:
                while left > 0:
                    b = stream.read(min(CHUNK, left))
                    if not b:
                        break
                    out.write(b)
                    h.update(b)
                    left -= len(b)
                out.flush()
                os.fsync(out.fileno())
            if left != 0:
                return 400, {'error': 'upload incomplete'}
            if h.hexdigest() != expected_sha:
                return 400, {'error': 'sha256 mismatch'}
            stem, ext = _stem_ext(name)
            with self._lock:
                # same content already here (or already imported) under this name or a (2), (3)... variant -> duplicate
                n = 1
                while True:
                    cand = name if n == 1 else '%s (%d)%s' % (stem, n, ext)
                    exists_here = os.path.exists(os.path.join(self.runs, cand))
                    in_imported = os.path.exists(os.path.join(self.imported, cand))
                    if not exists_here and not in_imported:
                        os.replace(tmp, os.path.join(self.runs, cand))   # atomic; cand is free
                        tmp = None
                        return 204, None
                    for d in (self.runs, self.imported):
                        p = os.path.join(d, cand)
                        if os.path.exists(p) and _sha256_file(p) == expected_sha:
                            return 200, {'duplicate': True}
                    n += 1
                    if n > 99:
                        return 409, {'error': 'too many name conflicts'}
        finally:
            if tmp and os.path.exists(tmp):
                os.unlink(tmp)

    def list_fits(self):
        out = []
        for n in sorted(os.listdir(self.runs)):
            p = os.path.join(self.runs, n)
            if n.endswith('.fit') and valid_name(n) and os.path.isfile(p):
                st = os.stat(p)
                out.append({'name': n, 'size': st.st_size, 'mtime': int(st.st_mtime)})
        return out

    def path_of(self, name):
        if not valid_name(name):
            return None
        p = os.path.join(self.runs, name)
        return p if os.path.isfile(p) else None

    def mark_done(self, name):
        if not valid_name(name) or not name.endswith('.fit'):
            return False
        stem, _ = _stem_ext(name)
        moved = False
        for n in (name, stem + '.raw.jsonl'):
            src = os.path.join(self.runs, n)
            if not os.path.isfile(src):
                continue
            s, e = _stem_ext(n)
            k = 1
            while True:
                dst = os.path.join(self.imported, n if k == 1 else '%s (%d)%s' % (s, k, e))
                if not os.path.exists(dst):
                    break
                k += 1
            os.replace(src, dst)
            moved = True
        return moved


# -------------------------------------------------------------------- HTTP glue for BaseHTTPRequestHandler
def _send_json(h, status, obj):
    body = json.dumps(obj).encode()
    h.send_response(status)
    h.send_header('Content-Type', 'application/json')
    h.send_header('Content-Length', str(len(body)))
    h.send_header('Cache-Control', 'no-store')
    try:
        h.end_headers()
        h.wfile.write(body)
    except (BrokenPipeError, ConnectionResetError):
        h.close_connection = True      # the phone went away mid-reply; nothing to do


def handle(h, inbox, method):
    """
    Call this from do_GET / do_PUT / do_POST AFTER the PIN gate has passed.
    Returns True if the request was for the inbox (and has been answered), False if it is not ours.
    """
    path = h.path.split('?', 1)[0]
    if not path.startswith(PREFIX):
        return False

    if method == 'PUT' and path.startswith(PREFIX + 'runs/'):
        if h.headers.get('X-IMS') != '1':
            _send_json(h, 403, {'error': 'missing X-IMS header'})
            return True
        name = unquote(path[len(PREFIX + 'runs/'):])
        cl = h.headers.get('Content-Length')
        length = int(cl) if cl and cl.isdigit() else None
        if length is not None and length > MAX_BYTES:
            _send_json(h, 413, {'error': 'file too large'})
            h.close_connection = True
            return True
        try:
            status, body = inbox.store(name, h.rfile, length, h.headers.get('X-IMS-Sha256'))
        except OSError as e:
            status, body = 500, {'error': 'storage error: %s' % e.__class__.__name__}
        if status == 204:
            h.send_response(204)
            h.end_headers()
        else:
            _send_json(h, status, body or {})
            if status in (400, 411, 413):
                h.close_connection = True   # body may be unread; do not reuse the connection
        return True

    if method == 'GET' and path == PREFIX + 'phone-setup':
        if h.headers.get('X-IMS') != '1':
            _send_json(h, 403, {'error': 'missing X-IMS header'})
            return True
        try:
            info = inbox.setup_info() if inbox.setup_info else None
        except Exception:
            info = None
        if not info:
            _send_json(h, 404, {'error': 'phone setup info not configured on the server'})
            return True
        _send_json(h, 200, {'address': str(info.get('address', '')), 'pin': str(info.get('pin', ''))})
        return True

    if method == 'GET' and path == PREFIX + 'list':
        _send_json(h, 200, {'runs': inbox.list_fits()})
        return True

    if method == 'GET' and path.startswith(PREFIX + 'file/'):
        p = inbox.path_of(unquote(path[len(PREFIX + 'file/'):]))
        if not p:
            _send_json(h, 404, {'error': 'not found'})
            return True
        size = os.path.getsize(p)
        h.send_response(200)
        h.send_header('Content-Type', 'application/octet-stream')
        h.send_header('Content-Length', str(size))
        h.send_header('Cache-Control', 'no-store')
        h.end_headers()
        with open(p, 'rb') as f:
            while True:
                b = f.read(CHUNK)
                if not b:
                    break
                h.wfile.write(b)
        return True

    if method == 'POST' and path == PREFIX + 'done':
        if h.headers.get('X-IMS') != '1':
            _send_json(h, 403, {'error': 'missing X-IMS header'})
            return True
        try:
            n = int(h.headers.get('Content-Length') or 0)
            data = json.loads(h.rfile.read(min(n, 4096)) or b'{}')
            ok = inbox.mark_done(str(data.get('name', '')))
        except (ValueError, TypeError):
            _send_json(h, 400, {'error': 'bad body'})
            return True
        _send_json(h, 200 if ok else 404, {'ok': ok})
        return True

    _send_json(h, 404, {'error': 'unknown inbox endpoint'})
    return True
