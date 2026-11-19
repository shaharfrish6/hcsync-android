import hashlib
import hmac
import json
import os
import re
import time
from http.server import BaseHTTPRequestHandler, HTTPServer


def verify(timestamp, signature, raw, secret, now=None):
    if not secret or not re.fullmatch(r'[0-9]+', timestamp) or not re.fullmatch(r'[a-f0-9]{64}', signature):
        return False
    try:
        if abs((time.time() if now is None else now) - int(timestamp)) > 300:
            return False
    except (ValueError, OverflowError):
        return False
    expected = hmac.new(secret.encode(), timestamp.encode() + b'.' + raw, hashlib.sha256).hexdigest()
    return hmac.compare_digest(signature, expected)


class Receiver(BaseHTTPRequestHandler):
    def do_POST(self):
        if self.path != '/hcsync':
            self.send_error(404)
            return
        try:
            size = int(self.headers.get('Content-Length', '-1'))
        except ValueError:
            size = -1
        if not 0 <= size <= 1_000_000:
            self.send_error(413)
            return
        raw = self.rfile.read(size)
        if not verify(self.headers.get('x-hcsync-timestamp', ''), self.headers.get('x-hcsync-signature', ''), raw, self.server.secret):
            self.send_error(401)
            return
        try:
            json.loads(raw)
        except (ValueError, UnicodeDecodeError):
            self.send_error(400)
            return
        # Durably enqueue before acknowledging in production; dedupe event id.
        self.send_response(204)
        self.end_headers()


if __name__ == '__main__':
    secret = os.environ['HCSYNC_WEBHOOK_SECRET']
    if not secret:
        raise ValueError('Set HCSYNC_WEBHOOK_SECRET')
    server = HTTPServer(('127.0.0.1', 3000), Receiver)
    server.secret = secret
    server.serve_forever()
