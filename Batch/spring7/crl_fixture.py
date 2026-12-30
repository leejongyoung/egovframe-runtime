"""Serve only the signed test certificates' reserved HTTPS origin. Never forward traffic."""

import http.server
import os
from pathlib import Path
import ssl
import subprocess
import sys
import threading


class Lists(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_CONNECT(self):
        if self.path != 'crl.batch.test:443':
            self.send_error(403)
            return
        self.send_response_only(200, 'Connection established')
        self.end_headers()
        with self.server.tls.wrap_socket(self.connection, server_side=True) as stream:
            Lists(stream, self.client_address, self.server)

    def do_GET(self):
        if not isinstance(self.connection, ssl.SSLSocket) or self.path not in self.server.paths:
            self.send_error(404)
            return
        try:
            data = self.server.paths[self.path].read_bytes()
        except FileNotFoundError:
            self.send_error(503)
            return
        self.send_response(200)
        self.send_header('Content-Type', 'application/pkix-crl')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def serve(keys, live, command):
    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), Lists) as server:
        server.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        server.tls.load_cert_chain(keys / 'tls.crt', keys / 'tls.key')
        server.paths = {'/' + name + '.crl': live / (name + '.crl')
                        for name in ('issuer', 'foreign', 'bridge', 'root', 'other')}
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            return subprocess.call(command, env=dict(os.environ, EGOV_TEST_CRL_PORT=str(server.server_port),
                                                    EGOV_TEST_CRL_TRUST=str(keys / 'trust.jks')))
        finally:
            server.shutdown()


if __name__ == '__main__':
    sys.exit(serve(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3:]))
