#!/usr/bin/env python3
"""Runs the inbox endpoints on a spare port (8799) behind a stand-in for the IMS PIN gate. Run: python3 test_phone_inbox.py"""
import hashlib, http.client, json, os, shutil, sys, tempfile, threading, unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import phone_inbox

PORT = int(os.environ.get('IMS_PORT', '8799'))
COOKIE = 'ims_auth=testcookie'


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    inbox = None

    def log_message(self, *a): pass

    def _gate(self):   # stand-in for the real _gate(): cookie required
        if COOKIE not in (self.headers.get('Cookie') or ''):
            self.send_response(401); self.send_header('Content-Length', '0'); self.end_headers()
            return False
        return True

    def _go(self, m):
        if not self._gate(): return
        if not phone_inbox.handle(self, self.inbox, m):
            self.send_response(404); self.send_header('Content-Length', '0'); self.end_headers()

    def do_GET(self): self._go('GET')
    def do_PUT(self): self._go('PUT')
    def do_POST(self): self._go('POST')


def sha(b): return hashlib.sha256(b).hexdigest()


class InboxTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.dir = tempfile.mkdtemp()
        Handler.inbox = phone_inbox.PhoneInbox(cls.dir, setup_info=lambda: {'address': 'http://192.168.1.190:8765', 'pin': 'TESTPIN'})
        cls.srv = ThreadingHTTPServer(('127.0.0.1', PORT), Handler)
        threading.Thread(target=cls.srv.serve_forever, daemon=True).start()
        cls.runs = os.path.join(cls.dir, 'inbox', 'runs')

    @classmethod
    def tearDownClass(cls):
        cls.srv.shutdown(); shutil.rmtree(cls.dir)

    def req(self, method, path, body=None, headers=None, cookie=True):
        c = http.client.HTTPConnection('127.0.0.1', PORT, timeout=10)
        h = {'X-IMS': '1'}
        if cookie: h['Cookie'] = COOKIE
        h.update(headers or {})
        c.request(method, path, body=body, headers=h)
        r = c.getresponse(); data = r.read(); c.close()
        return r.status, data

    def put(self, name, data, sha_hex=None, **kw):
        return self.req('PUT', '/__inbox/runs/' + name.replace(' ', '%20'), data,
                        {'X-IMS-Sha256': sha_hex or sha(data), 'Content-Type': 'application/octet-stream'}, **kw)

    def setUp(self):
        for d in (self.runs, os.path.join(self.runs, 'imported')):
            for n in os.listdir(d):
                p = os.path.join(d, n)
                if os.path.isfile(p): os.unlink(p)

    def test_phone_setup(self):
        s, body = self.req('GET', '/__inbox/phone-setup')
        self.assertEqual(s, 200)
        self.assertEqual(json.loads(body), {'address': 'http://192.168.1.190:8765', 'pin': 'TESTPIN'})
        self.assertEqual(self.req('GET', '/__inbox/phone-setup', cookie=False)[0], 401)   # behind the PIN gate
        self.assertEqual(self.req('GET', '/__inbox/phone-setup', headers={'X-IMS': '0'})[0], 403)

    def test_phone_setup_not_configured(self):
        saved = Handler.inbox.setup_info; Handler.inbox.setup_info = None
        try: self.assertEqual(self.req('GET', '/__inbox/phone-setup')[0], 404)
        finally: Handler.inbox.setup_info = saved

    def test_requires_pin_cookie(self):
        self.assertEqual(self.put('a.fit', b'x', cookie=False)[0], 401)
        self.assertEqual(self.req('GET', '/__inbox/list', cookie=False)[0], 401)

    def test_requires_x_ims_header(self):
        s, _ = self.req('PUT', '/__inbox/runs/a.fit', b'x', {'X-IMS': '0', 'X-IMS-Sha256': sha(b'x')})
        self.assertEqual(s, 403)

    def test_upload_stores_atomically(self):
        d = os.urandom(300_000)
        self.assertEqual(self.put('2026-12-19_080000.fit', d)[0], 204)
        self.assertEqual(open(os.path.join(self.runs, '2026-12-19_080000.fit'), 'rb').read(), d)
        self.assertEqual([n for n in os.listdir(self.runs) if n.startswith('.tmp')], [])

    def test_duplicate(self):
        self.put('a.fit', b'same')
        s, body = self.put('a.fit', b'same')
        self.assertEqual(s, 200); self.assertEqual(json.loads(body), {'duplicate': True})
        self.assertEqual(sorted(n for n in os.listdir(self.runs) if n.endswith('.fit')), ['a.fit'])

    def test_conflict_never_overwrites(self):
        self.put('a.fit', b'one'); self.assertEqual(self.put('a.fit', b'two')[0], 204)
        self.assertEqual(open(os.path.join(self.runs, 'a.fit'), 'rb').read(), b'one')
        self.assertEqual(open(os.path.join(self.runs, 'a (2).fit'), 'rb').read(), b'two')
        self.assertEqual(self.put('a.fit', b'three')[0], 204)
        self.assertTrue(os.path.exists(os.path.join(self.runs, 'a (3).fit')))
        self.assertEqual(self.put('a.fit', b'two')[0], 200)      # matches the (2) variant: duplicate

    def test_hash_mismatch_rejected_and_nothing_left(self):
        s, _ = self.put('a.fit', b'data', sha_hex=sha(b'other'))
        self.assertEqual(s, 400); self.assertEqual(os.listdir(self.runs), ['imported'])

    def test_bad_names(self):
        for bad in ['a.txt', '..%2Fx.fit', '.hidden.fit', 'a%2Fb.fit', 'x' * 120 + '.fit', 'a.fit.exe']:
            s, _ = self.req('PUT', '/__inbox/runs/' + bad, b'x', {'X-IMS-Sha256': sha(b'x')})
            self.assertEqual(s, 400, bad)
        self.assertEqual(os.listdir(self.runs), ['imported'])

    def test_missing_or_bad_sha(self):
        self.assertEqual(self.req('PUT', '/__inbox/runs/a.fit', b'x')[0], 400)
        self.assertEqual(self.put('a.fit', b'x', sha_hex='zz')[0], 400)

    def test_oversize_refused_before_reading(self):
        c = http.client.HTTPConnection('127.0.0.1', PORT, timeout=10)
        c.putrequest('PUT', '/__inbox/runs/big.fit'); c.putheader('Cookie', COOKIE); c.putheader('X-IMS', '1')
        c.putheader('X-IMS-Sha256', sha(b'')); c.putheader('Content-Length', str(201 * 1024 * 1024)); c.endheaders()
        self.assertEqual(c.getresponse().status, 413); c.close()

    def test_cut_off_upload_leaves_nothing(self):
        import socket
        s = socket.create_connection(('127.0.0.1', PORT), timeout=5)
        s.sendall(('PUT /__inbox/runs/cut.fit HTTP/1.1\r\nHost: x\r\nCookie: %s\r\nX-IMS: 1\r\nX-IMS-Sha256: %s\r\nContent-Length: 1000\r\n\r\n' % (COOKIE, sha(b'x' * 1000))).encode() + b'x' * 100)
        s.shutdown(socket.SHUT_WR); s.recv(1000); s.close()
        import time; time.sleep(0.3)
        self.assertEqual(os.listdir(self.runs), ['imported'])

    def test_list_file_done_flow(self):
        self.put('r1.fit', b'FIT1'); self.put('r1.raw.jsonl', b'RAW1'); self.put('r2.fit', b'FIT2')
        s, body = self.req('GET', '/__inbox/list')
        names = [r['name'] for r in json.loads(body)['runs']]
        self.assertEqual(names, ['r1.fit', 'r2.fit'])             # raw files are not listed
        self.assertEqual(self.req('GET', '/__inbox/file/r1.fit'), (200, b'FIT1'))
        self.assertEqual(self.req('GET', '/__inbox/file/..%2Fx')[0], 404)
        s, body = self.req('POST', '/__inbox/done', json.dumps({'name': 'r1.fit'}).encode())
        self.assertEqual(s, 200)
        self.assertTrue(os.path.exists(os.path.join(self.runs, 'imported', 'r1.fit')))
        self.assertTrue(os.path.exists(os.path.join(self.runs, 'imported', 'r1.raw.jsonl')))
        names = [r['name'] for r in json.loads(self.req('GET', '/__inbox/list')[1])['runs']]
        self.assertEqual(names, ['r2.fit'])

    def test_reupload_after_import_is_duplicate_not_reimported(self):
        self.put('r1.fit', b'FIT1'); self.req('POST', '/__inbox/done', json.dumps({'name': 'r1.fit'}).encode())
        s, body = self.put('r1.fit', b'FIT1')
        self.assertEqual((s, json.loads(body)), (200, {'duplicate': True}))
        self.assertEqual(json.loads(self.req('GET', '/__inbox/list')[1])['runs'], [])

    def test_done_unknown_or_bad(self):
        self.assertEqual(self.req('POST', '/__inbox/done', json.dumps({'name': 'nope.fit'}).encode())[0], 404)
        self.assertEqual(self.req('POST', '/__inbox/done', b'not json')[0], 400)
        self.assertEqual(self.req('POST', '/__inbox/done', json.dumps({'name': '../x.fit'}).encode())[0], 404)

    def test_names_with_spaces_and_parens(self):
        self.assertEqual(self.put('Run (final) 1.fit', b'x')[0], 204)
        self.assertTrue(os.path.exists(os.path.join(self.runs, 'Run (final) 1.fit')))


if __name__ == '__main__':
    unittest.main(verbosity=1)
