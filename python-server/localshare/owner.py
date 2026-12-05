"""Remember LAN owner browsers; persist token hashes, never bearer credentials."""
import hashlib
import json
import math
import os
from pathlib import Path
import re
import secrets
import stat
import threading
import time

from .auth import Client, HOST, equal

LIFETIME = 365 * 24 * 3600
RENEW_AFTER = 24 * 3600
MAX_BROWSERS = 32
HEX = re.compile(r'[a-f0-9]{64}')


class RememberedOwners:
    def __init__(self, path, clock=time.time, nonce_clock=time.monotonic):
        self.path = Path(path)
        self.clock, self.nonce_clock = clock, nonce_clock
        self.lock = threading.RLock()
        self.nonce = None
        self.nonce_expires = 0
        self.clients = {}
        self.records = self._load()

    def _check_path(self):
        if self.path.is_symlink() or self.path.resolve().parent != self.path.parent.resolve():
            raise OSError('Owner trust file must be a private regular file.')
        if self.path.exists() and not stat.S_ISREG(self.path.stat().st_mode):
            raise OSError('Owner trust file must be a private regular file.')

    def _load(self):
        self._check_path()
        try:
            with self.path.open('rb') as stream:
                payload = stream.read(32769)
        except FileNotFoundError:
            return {}
        try:
            if len(payload) > 32768:
                raise ValueError()
            data = json.loads(payload)
            if data.get('version') != 1 or not isinstance(data.get('browsers'), dict) or len(data['browsers']) > MAX_BROWSERS:
                raise ValueError()
            for digest, record in data['browsers'].items():
                if not HEX.fullmatch(digest) or not isinstance(record, dict) or not HEX.fullmatch(record.get('csrf', '')):
                    raise ValueError()
                if any(type(record.get(k)) not in (int, float) or not math.isfinite(record[k]) for k in ('expires', 'renewed')):
                    raise ValueError()
                if not 0 <= record['expires'] - record['renewed'] <= LIFETIME:
                    raise ValueError()
            self.path.chmod(0o600)
            return data['browsers']
        except (ValueError, TypeError, AttributeError):
            raise ValueError('Owner trust file is invalid. Restore its private backup or move it aside while the server is stopped and verify browsers with a new startup link.') from None

    def _save(self, records):
        self._check_path()
        temporary = self.path.with_name('.owner-' + secrets.token_hex(16) + '.tmp')
        try:
            descriptor = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(descriptor, 'w', encoding='utf-8', newline='\n') as stream:
                json.dump({'version': 1, 'browsers': records}, stream, separators=(',', ':'))
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(temporary, self.path)
        finally:
            temporary.unlink(missing_ok=True)

    @staticmethod
    def digest(secret):
        return hashlib.sha256(secret.encode('ascii')).hexdigest() if isinstance(secret, str) and HEX.fullmatch(secret) else None

    def invite(self):
        with self.lock:
            self.nonce = secrets.token_hex(32)
            self.nonce_expires = self.nonce_clock() + 300
            return self.nonce

    def bootstrap(self, token):
        with self.lock:
            if self.nonce_clock() >= self.nonce_expires:
                self.nonce = None
            if not self.nonce or not equal(token, self.nonce):
                return None
            now = self.clock()
            records = {k: v for k, v in self.records.items() if v['expires'] > now}
            if len(records) >= MAX_BROWSERS:
                raise ValueError('Remembered owner browser limit reached. Forget an unused browser first.')
            client = Client(HOST, secrets.token_hex(32), secrets.token_hex(32), 'Host', 'LAN', now + LIFETIME)
            digest = self.digest(client.secret)
            records[digest] = dict(csrf=client.csrf, expires=client.expires, renewed=now)
            self._save(records)
            self.clients[digest] = client
            self.records = records
            self.nonce = None
            return client

    def authenticate(self, secret):
        # Final Store gates call this while holding client.lock. Keep lookup free
        # of the authority lock; mutations publish a complete new record map.
        digest = self.digest(secret)
        record = self.records.get(digest)
        if not record or record['expires'] <= self.clock():
            return None
        client = self.clients.get(digest)
        if client is None:
            client = self.clients.setdefault(digest, Client(HOST, secret, record['csrf'], 'Host', 'LAN', record['expires']))
        return client if not client.revoked and self.records.get(digest) is record else None

    def renew(self, client):
        # All paths that need both locks take client.lock first.
        with client.lock, self.lock:
            if self.authenticate(client.secret) is not client:
                return False
            digest = self.digest(client.secret)
            record = self.records[digest]
            now = self.clock()
            if now - record['renewed'] < RENEW_AFTER:
                return False
            records = dict(self.records)
            records[digest] = dict(record, expires=now + LIFETIME, renewed=now)
            self._save(records)
            self.records = records
            client.expires = now + LIFETIME
            return True

    def invalidate(self, client):
        with client.lock, self.lock:
            digest = self.digest(client.secret)
            records = dict(self.records)
            records.pop(digest, None)
            self._save(records)
            self.records = records
            client.revoked = True
            self.clients.pop(digest, None)

    def reset(self):
        # Listener shutdown/network loss invalidates invitations, not browser trust.
        with self.lock:
            self.nonce = None
            self.nonce_expires = 0
