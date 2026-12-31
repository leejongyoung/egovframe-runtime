"""Serve only the signed test certificates' HTTP(S) origins. Never forward traffic."""

import base64
import hashlib
import http.server
import os
from pathlib import Path
import re
import ssl
import subprocess
import sys
import tempfile
import threading
from urllib.parse import urlsplit


def sign(key, message):
    with tempfile.NamedTemporaryFile() as payload:
        payload.write(message.encode('ascii'))
        payload.flush()
        signature = subprocess.check_output(['openssl', 'pkeyutl', '-sign', '-rawin', '-inkey',
                                             key, '-in', payload.name])
    return base64.b64encode(signature).decode('ascii')


class Publisher:
    """Issue only for the test operator's active files, never for the ledger's response body."""

    def __init__(self, keys, active):
        self.keys = keys
        self.active = active
        self.releases = {}
        self.lock = threading.Lock()

    def attest(self, ca, name, nonce):
        with self.lock:
            digest = hashlib.sha256((self.active / name).read_bytes()).hexdigest()
            current = self.releases.get(ca)
            key = self.keys / (ca + '.key')
            if not current or current[0] != digest:
                key.unlink(missing_ok=True)
                subprocess.run(['openssl', 'genpkey', '-algorithm', 'Ed25519', '-out', key], check=True)
                der = subprocess.check_output(['openssl', 'pkey', '-in', key, '-pubout', '-outform', 'DER'])
                public = base64.b64encode(der).decode('ascii')
                approval = sign(self.keys / 'release-root.key', f'egovframe-batch-release-v1\n{ca}\n{digest}\n{public}\n')
                self.releases[ca] = digest, public, approval
            _, public, approval = self.releases[ca]
            live = sign(key, f'egovframe-batch-live-v1\n{ca}\n{nonce}\n{digest}\n')
            return public, approval, live


class Lists(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_CONNECT(self):
        if self.path not in ('crl.batch.test:443', 'pki.batch.internal:443', '10.23.45.67:443',
                             'crl.batch.local:443', 'witness.batch.test:443', 'ledger.batch.test:443'):
            self.send_error(403)
            return
        self.send_response_only(200, 'Connection established')
        self.end_headers()
        with self.server.tls.wrap_socket(self.connection, server_side=True) as stream:
            Lists(stream, self.client_address, self.server)

    def proof(self, path, nonce, data):
        saved = path.with_suffix('.proof')
        if path.with_suffix('.replay').exists():
            return saved.read_text()
        ca = Path(self.path).stem
        message = f'egovframe-batch-crl-v1\n{ca}\n{nonce}\n{hashlib.sha256(data).hexdigest()}\n'
        proof = sign(self.server.ledger_key, message)
        saved.write_text(proof)
        return proof

    def release(self, path, nonce):
        ca = Path(self.path).stem
        headers = self.server.publisher.attest(ca, path.name, nonce)
        saved = path.with_suffix('.ticket')
        if path.with_suffix('.retired').exists():
            return saved.read_text().splitlines()
        if path.with_suffix('.save').exists():
            saved.write_text('\n'.join(headers))
        return headers

    def do_GET(self):
        if any(header in self.headers for header in ('Authorization', 'Cookie', 'Proxy-Authorization')):
            self.send_error(403)
            return
        if isinstance(self.connection, ssl.SSLSocket):
            if 'no-cache' not in self.headers.get('Cache-Control', ''):
                self.send_error(412)
                return
            url = 'https://' + self.headers['Host'] + self.path
        else:
            url = self.path
        if url not in self.server.paths:
            self.send_error(404)
            return
        try:
            data = self.server.paths[url].read_bytes()
        except FileNotFoundError:
            self.send_error(503)
            return
        path = self.server.paths[url]
        proof = None
        release = None
        if url.startswith('https://ledger.batch.test/'):
            nonce = self.headers.get('Batch-CRL-Nonce', '')
            if not re.fullmatch('[a-f0-9]{64}', nonce):
                self.send_error(400)
                return
            if not path.with_suffix('.unsigned').exists():
                proof = self.proof(path, nonce, data)
            if not path.with_suffix('.offline').exists():
                release = self.release(path, nonce)
            if path.with_suffix('.substitute').exists():
                data = path.with_suffix('.substitute').read_bytes()
        self.send_response(200)
        if proof:
            self.send_header('Batch-CRL-Proof', proof)
        if release:
            public, approval, live = release
            self.send_header('Batch-CRL-Release-Key', public)
            self.send_header('Batch-CRL-Release-Proof', approval)
            if not path.with_suffix('.no-live').exists():
                self.send_header('Batch-CRL-Live-Proof', live)
        if path.with_suffix('.aged').exists():
            self.send_header('Age', '60')
        self.send_header('Content-Type', 'application/pkix-crl')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def serve(keys, live, command):
    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), Lists) as server:
        server.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        server.tls.load_cert_chain(keys / 'tls.crt', keys / 'tls.key')
        server.paths = {url: live / urlsplit(url).path.lstrip('/') for url in (
            'http://crl.batch.test/issuer.crl',
            'https://crl.batch.test/foreign.crl',
            'http://10.23.45.67/bridge.crl',
            'https://pki.batch.internal/root.crl',
            'http://crl.batch.local/other.crl',
        )}
        for url, path in list(server.paths.items()):
            server.paths['https://witness.batch.test/' + path.name] = live.parent / 'witness' / path.name
            if url.startswith('http://'):
                server.paths['https://' + url[7:]] = live.parent / 'authority' / path.name
        server.ledger_key = keys / 'ledger.key'
        server.publisher = Publisher(keys, live.parent / 'active')
        for name in ('issuer', 'foreign', 'bridge', 'root'):
            ca = hashlib.sha256((live.parent / (name + '.cer')).read_bytes()).hexdigest()
            server.paths['https://ledger.batch.test/latest/' + ca + '.crl'] = live.parent / 'ledger' / (name + '.crl')
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            return subprocess.call(command, env=dict(os.environ, EGOV_TEST_CRL_PORT=str(server.server_port),
                                                    EGOV_TEST_CRL_TRUST=str(keys / 'trust.jks')))
        finally:
            server.shutdown()


if __name__ == '__main__':
    sys.exit(serve(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3:]))
