"""Private durable metadata and bounded streaming primitives; no original is ever removed."""
import hashlib
import json
import mimetypes
import os
import pathlib
import re
import shutil
import sqlite3
import threading
import time
import uuid
from contextlib import contextmanager, nullcontext
from .auth import HOST

BUFFER=65536
MAX_FILE=25*1024**3
DEFAULT_QUOTA=100*1024**3
DEFAULT_CLIENT_QUOTA=25*1024**3
MAX_TEXT=1024**2
ID=re.compile(r'^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$')

def valid_id(value): return isinstance(value,str) and bool(ID.fullmatch(value))
def safe_name(value): return ''.join(c for c in str(value).replace('\\','/').rsplit('/',1)[-1] if c>=' ' and c!='\x7f')[:180] or 'File'
def safe_mime(value): return value if re.fullmatch(r'[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+',value or '') else 'application/octet-stream'

class Lease:
    def __init__(self,path):
        self.file=open(path,'a+b')
        if self.file.tell()==0:self.file.write(b'0');self.file.flush()
        self.file.seek(0)
        try:
            if os.name=='nt':
                import msvcrt
                msvcrt.locking(self.file.fileno(),msvcrt.LK_NBLCK,1)
            else:
                import fcntl
                fcntl.flock(self.file.fileno(),fcntl.LOCK_EX|fcntl.LOCK_NB)
        except OSError:
            self.file.close();raise RuntimeError('Another LocalShare process owns this workspace.') from None
    def close(self): self.file.close()

class Store:
    def __init__(self,directory,quota=DEFAULT_QUOTA,client_quota=DEFAULT_CLIENT_QUOTA,headroom=256*1024**2,free=None):
        self.directory=pathlib.Path(directory).resolve();self.directory.mkdir(parents=True,exist_ok=True)
        try:self.directory.chmod(0o700)
        except OSError:pass
        self.lease=Lease(self.directory/'workspace.lock')
        self.lock=threading.RLock();self.quota=quota;self.client_quota=client_quota;self.headroom=headroom
        self.free=free or (lambda:shutil.disk_usage(self.directory).free)
        self.db=sqlite3.connect(self.directory/'index.sqlite3',check_same_thread=False)
        self.db.execute('PRAGMA journal_mode=WAL');self.db.execute('PRAGMA synchronous=FULL')
        self.db.execute('CREATE TABLE IF NOT EXISTS items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)');self.db.commit()
        self.items={row[0]:json.loads(row[1]) for row in self.db.execute('SELECT id,payload FROM items')}
        if len(self.items)>1000:raise ValueError('Workspace metadata exceeds its limit.')
        self.reservations={};self.transfers={};self.generation=0;self.version=0;self.free_at=0;self.free_bytes=0;self.written=0;self.closed=False
        self.cleanup()

    def close(self):
        with self.lock:
            if self.closed:return
            self.closed=True;self.cancel_all();self.db.close();self.lease.close()
    def changed(self):
        with self.lock:self.version+=1
    def cleanup(self):
        with self.lock:
            active={r['item'] for r in self.reservations.values()}
            for path in self.directory.iterdir():
                if valid_id(path.stem) and path.suffix in ('.part','.bin','.txt') and path.stem not in active and (path.suffix=='.part' or path.stem not in self.items):
                    try:path.unlink()
                    except OSError:pass
            self.free_at=0
    def available(self,fresh=False):
        if fresh or time.monotonic()-self.free_at>.25 or self.written>=4*1024**2:
            self.free_bytes=self.free();self.free_at=time.monotonic();self.written=0
        return self.free_bytes
    def managed(self):return sum(i['size'] for i in self.items.values() if not i.get('_reference'))
    def storage(self):
        with self.lock:
            reserved=sum(r['size'] for r in self.reservations.values());remaining=sum(r['remaining'] for r in self.reservations.values())
            return dict(availableBytes=max(0,min(self.available()-remaining-self.headroom,self.quota-self.managed()-reserved)),managedBytes=self.managed(),reservedBytes=reserved,quotaBytes=self.quota,minimumFreeBytes=self.headroom)
    def public(self,item,owner):
        return {k:v for k,v in item.items() if not k.startswith('_')} | dict(canDelete=owner==HOST or owner==item['_owner'],referenced=bool(item.get('_reference')))
    def snapshot(self,owner,page=0):
        if not isinstance(page,int) or page<0:raise ValueError('Invalid page')
        with self.lock:
            all_items=sorted(self.items.values(),key=lambda i:i['created'],reverse=True)
            transfers=[]
            for t in self.transfers.values():
                speed=int(t['done']/max(.001,time.monotonic()-t['_started']))
                transfers.append({k:v for k,v in t.items() if not k.startswith('_')} | dict(canCancel=owner==HOST or owner==t['_owner'],speed=speed,remainingSeconds=max(0,t['total']-t['done'])//speed if speed else None))
            return dict(items=[self.public(i,owner) for i in all_items[page*100:page*100+100]],totalItems=len(all_items),page=page,pageSize=100,hasMore=(page+1)*100<len(all_items),transfers=transfers,storage=self.storage())
    def find(self,item_id):
        with self.lock:return self.items.get(item_id)
    def path(self,item):return self.directory/(item['id']+('.txt' if item.get('text') is not None else '.bin'))
    def _persist(self,item):
        with self.db:self.db.execute('INSERT INTO items VALUES (?,?)',(item['id'],json.dumps(item,separators=(',',':'))))
        self.items[item['id']]=item;self.changed()
    def _admit(self,owner,size):
        if self.managed()+sum(r['size'] for r in self.reservations.values())+size>self.quota:raise ValueError('Workspace quota exceeded')
        owned=sum(i['size'] for i in self.items.values() if i['_owner']==owner and not i.get('_reference'))
        if owner!=HOST and owned+sum(r['size'] for r in self.reservations.values() if r['owner']==owner)+size>self.client_quota:raise ValueError('Client quota exceeded')
        if self.available(True)-sum(r['remaining'] for r in self.reservations.values())<self.headroom+4*1024**2+size:raise ValueError('Not enough storage')
        if len(self.items)+len(self.reservations)>=1000:raise ValueError('History is full')
    def begin(self,owner,name,mime,size,transfer_id=None):
        if not 0<=size<=MAX_FILE:raise ValueError('Invalid size')
        tid=transfer_id or str(uuid.uuid4())
        if not valid_id(tid):raise ValueError('Invalid transfer ID')
        with self.lock:
            if tid in self.reservations or (tid in self.transfers and self.transfers[tid]['state']=='transferring'):raise ValueError('Transfer ID already in use')
            self._admit(owner,size);item_id=str(uuid.uuid4())
            r=dict(owner=owner,size=size,remaining=size,item=item_id,generation=self.generation,cancel=threading.Event())
            self.reservations[tid]=r
            self.transfers[tid]=dict(id=tid,name=safe_name(name),total=size,done=0,direction='upload',state='transferring',_owner=owner,_started=time.monotonic())
            self.changed();return tid,r
    def write(self,tid,file,data):
        with self.lock:
            r=self.reservations[tid]
            if r['cancel'].is_set() or r['generation']!=self.generation:raise InterruptedError('Cancelled')
            if len(data)>r['remaining']:raise ValueError('Excess data')
            if self.available()-sum(x['remaining'] for x in self.reservations.values())<self.headroom:raise ValueError('Storage headroom exhausted')
            file.write(data);r['remaining']-=len(data);self.free_bytes=max(0,self.free_bytes-len(data));self.written+=len(data)
            self.transfers[tid]['done']+=len(data);self.changed()
    @contextmanager
    def authorized(self,client,valid):
        # Lock order: store -> authorization; revoke never holds authorization while entering store.
        with client.lock:
            if not valid(client):raise PermissionError('Authorization revoked')
            yield
    def commit(self,tid,client,valid,name,mime,source,digest,text=None):
        with self.lock:
            r=self.reservations[tid]
            with self.authorized(client,valid):
                if r['cancel'].is_set() or r['generation']!=self.generation or r['remaining']:raise InterruptedError('Cancelled or incomplete')
                if text is not None and sum(i['size'] for i in self.items.values() if i.get('text') is not None)+r['size']>8*MAX_TEXT:raise ValueError('Text history full')
                item=dict(id=r['item'],name='Text' if text is not None else safe_name(name),mime='text/plain' if text is not None else safe_mime(mime),size=r['size'],created=int(time.time()*1000),source=source,text=text[:512] if text is not None else None,textTruncated=text is not None and len(text)>512,sha256=digest,_owner=r['owner'])
                os.replace(self.directory/(r['item']+'.part'),self.path(item));self._persist(item)
                self.reservations.pop(tid);self.transfers[tid]['state']='complete';self.trim();return item
    def abort(self,tid):
        with self.lock:
            r=self.reservations.pop(tid,None)
            if r:
                for suffix in ('.part','.bin','.txt'):
                    p=self.directory/(r['item']+suffix)
                    if r['item'] not in self.items:
                        try:p.unlink()
                        except OSError:pass
                if tid in self.transfers:self.transfers[tid]['state']='cancelled' if r['cancel'].is_set() else 'failed'
            self.free_at=0;self.trim();self.changed()
    def trim(self):
        complete=[k for k,v in self.transfers.items() if v['state']!='transferring']
        for key in complete[:-20]:self.transfers.pop(key,None)
    def cancel(self,tid,owner,client=None,valid=None):
        with self.lock:
            with self.authorized(client,valid) if client is not None else nullcontext():
                r=self.reservations.get(tid)
                if r and (owner==HOST or r['owner']==owner):r['cancel'].set();self.changed()
                transfer=self.transfers.get(tid)
                if transfer and transfer.get('_cancel') and (owner==HOST or transfer['_owner']==owner):transfer['_cancel'].set();self.changed()
    def cancel_owner(self,owner):
        with self.lock:
            for r in self.reservations.values():
                if r['owner']==owner:r['cancel'].set()
            for t in self.transfers.values():
                if t['_owner']==owner and t.get('_cancel'):t['_cancel'].set()
    def cancel_all(self):
        with self.lock:
            for r in self.reservations.values():r['cancel'].set()
            for t in self.transfers.values():
                if t.get('_cancel'):t['_cancel'].set()
    def download_begin(self,owner,name,total):
        with self.lock:
            tid=str(uuid.uuid4());cancel=threading.Event()
            self.transfers[tid]=dict(id=tid,name=name,total=total,done=0,direction='download',state='transferring',_owner=owner,_started=time.monotonic(),_cancel=cancel)
            self.changed();return tid,cancel
    def download_progress(self,tid,count):
        with self.lock:self.transfers[tid]['done']+=count;self.changed()
    def download_end(self,tid,success):
        with self.lock:
            t=self.transfers.get(tid)
            if t:t['state']='cancelled' if t['_cancel'].is_set() else 'complete' if success else 'interrupted'
            self.trim();self.cleanup();self.changed()
    def delete(self,item_id,client,valid):
        with self.lock:
            item=self.items.get(item_id)
            if not item:return
            if client.id!=HOST and item['_owner']!=client.id:raise PermissionError('Not owned')
            with self.authorized(client,valid):
                with self.db:self.db.execute('DELETE FROM items WHERE id=?',(item_id,))
                self.items.pop(item_id)
                if not item.get('_reference'):
                    try:self.path(item).unlink()
                    except OSError:pass
                self.cleanup();self.changed()
    def clear(self,client=None,valid=None):
        with self.lock:
            with self.authorized(client,valid) if client is not None else nullcontext():
                self.generation+=1;self.cancel_all()
                with self.db:self.db.execute('DELETE FROM items')
                self.items.clear();self.cleanup();self.changed()
    def add_reference(self,path,client=None,valid=None):
        p=pathlib.Path(path).absolute()
        if not p.is_absolute() or str(p).startswith(('\\\\','//')):raise ValueError('Select a local file')
        for part in (p,*p.parents):
            if part.is_symlink() or getattr(part,'is_junction',lambda:False)():raise ValueError('Links are not accepted')
        p=p.resolve(strict=True)
        if p.is_relative_to(self.directory) or not p.is_file():raise ValueError('Private workspace or nonfile source')
        stat=p.stat()
        if not 0<=stat.st_size<=MAX_FILE:raise ValueError('Invalid size')
        with self.lock:
            with self.authorized(client,valid) if client is not None else nullcontext():
                if len(self.items)>=1000 or self.available(True)<self.headroom+4*1024**2:raise ValueError('Storage unavailable')
                item=dict(id=str(uuid.uuid4()),name=safe_name(p.name),mime=safe_mime(mimetypes.guess_type(p.name)[0]),size=stat.st_size,created=int(time.time()*1000),source='Host',text=None,textTruncated=False,sha256=None,_owner=HOST,_reference=str(p),_mtime=stat.st_mtime_ns)
                self._persist(item);return item
    def open(self,item,offset=0):
        if not 0<=offset<=item['size']:raise ValueError('Invalid offset')
        p=pathlib.Path(item['_reference']) if item.get('_reference') else self.path(item)
        if item.get('_reference'):
            for part in (p,*p.parents):
                if part.is_symlink() or getattr(part,'is_junction',lambda:False)():raise ValueError('Original source changed')
            stat=p.stat()
            if stat.st_size!=item['size'] or stat.st_mtime_ns!=item['_mtime']:raise ValueError('Original source changed')
        file=open(p,'rb');file.seek(offset);return file
    def read_text(self,item):
        with self.open(item) as file:
            data=file.read(MAX_TEXT+1)
            if len(data)>MAX_TEXT:raise ValueError('Text exceeds limit')
            return data.decode('utf-8')
