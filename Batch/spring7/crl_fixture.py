"""Serve only the signed test certificates' HTTP(S) origins. Never forward traffic."""

import http.server
import os
from pathlib import Path
import ssl
import subprocess
import sys
import threading
from urllib.parse import urlsplit


class Lists(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_CONNECT(self):
        if self.path not in ('crl.batch.test:443', 'pki.batch.internal:443', '10.23.45.67:443',
                             'crl.batch.local:443', 'witness.batch.test:443'):
            self.send_error(403)
            return
        self.send_response_only(200, 'Connection established')
        self.end_headers()
        with self.server.tls.wrap_socket(self.connection, server_side=True) as stream:
            Lists(stream, self.client_address, self.server)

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
        self.send_response(200)
        if self.server.paths[url].with_suffix('.aged').exists():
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
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            return subprocess.call(command, env=dict(os.environ, EGOV_TEST_CRL_PORT=str(server.server_port),
                                                    EGOV_TEST_CRL_TRUST=str(keys / 'trust.jks')))
        finally:
            server.shutdown()


if __name__ == '__main__':
    sys.exit(serve(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3:]))
