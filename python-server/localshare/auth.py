"""In-memory identities. Source IP is display metadata, never an owner identifier."""
import hmac
import secrets
import threading
import time
from dataclasses import dataclass, field

HOST = 'host'

@dataclass
class Client:
    id: str
    secret: str = field(repr=False)
    csrf: str = field(repr=False)
    name: str
    address: str
    expires: float
    revoked: bool = False
    lock: threading.RLock = field(default_factory=threading.RLock, repr=False)

def equal(a, b):
    return isinstance(a, str) and isinstance(b, str) and hmac.compare_digest(a.encode(), b.encode())

class Pairing:
    def __init__(self, clock=time.time):
        self.clock=clock; self.lock=threading.RLock(); self.clients={}; self.window=0; self.attempts=0
        self.renew()

    def renew(self):
        with self.lock:
            self.pin=str(100000+secrets.randbelow(900000)); self.token=secrets.token_hex(32); self.expires=self.clock()+300

    def list(self):
        with self.lock:
            for c in list(self.clients.values()):
                if not self.valid(c): self.revoke(c.id)
            return sorted(self.clients.values(), key=lambda c:c.name)

    def pair(self, code, name, address):
        with self.lock:
            now=self.clock()
            if now-self.window>=60: self.window=now; self.attempts=0
            token=equal(code,self.token)
            if not token: self.attempts+=1
            if (not token and self.attempts>10) or now>=self.expires or len(self.list())>=8: return None
            if not token and not equal(code,self.pin): return None
            c=Client('client_'+secrets.token_hex(16),secrets.token_hex(32),secrets.token_hex(32),
                     ''.join(x for x in str(name) if x>=' ' and x!='\x7f')[:60] or 'Browser',address,now+43200)
            self.clients[c.secret]=c
            if token: self.token=secrets.token_hex(32)
            return c

    def valid(self,c): return not c.revoked and c.expires>self.clock() and self.clients.get(c.secret) is c
    def authenticate(self,secret):
        c=self.clients.get(secret)
        return c if c and self.valid(c) else None
    def revoke(self,owner):
        # Never acquire a store lock while holding this client authorization lock.
        for c in list(self.clients.values()):
            if c.id==owner:
                with c.lock: c.revoked=True; self.clients.pop(c.secret,None)
    def clear(self):
        with self.lock:
            for c in list(self.clients.values()): self.revoke(c.id)

class ControlAuth:
    def __init__(self,nonce_clock=time.monotonic):
        self.nonce_clock=nonce_clock;self.nonce=secrets.token_hex(32);self.nonce_expires=nonce_clock()+300
        self.client=None;self.lock=threading.RLock()
    def invite(self):
        with self.lock:
            self.nonce=secrets.token_hex(32);self.nonce_expires=self.nonce_clock()+300;return self.nonce
    def bootstrap(self, token):
        with self.lock:
            if self.nonce_clock()>=self.nonce_expires:self.nonce=None
            if not self.nonce or not equal(token,self.nonce): return None
            self.nonce=None
            if self.client:self.invalidate(self.client)
            self.client=Client(HOST,secrets.token_hex(32),secrets.token_hex(32),'Host','127.0.0.1',time.time()+43200)
            return self.client
    def invalidate(self,client):
        with client.lock:client.revoked=True
    def reset(self):
        with self.lock:
            self.nonce=None;self.nonce_expires=0
            if self.client:self.invalidate(self.client)
            self.client=None
    def authenticate(self,secret):
        c=self.client
        return c if c and not c.revoked and c.expires>time.time() and equal(secret,c.secret) else None
