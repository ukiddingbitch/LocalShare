"""Distinct LAN-owner, client and optional loopback authorities with bounded I/O."""
import asyncio
import hashlib
import io
import json
import os
import pathlib
import re
import time
import uuid
import zipfile
from contextlib import asynccontextmanager
from aiohttp import web
from PIL import Image
from .auth import Pairing, ControlAuth, HOST, equal
from .owner import RememberedOwners, LIFETIME
from .guard import runner_for
from .store import Store, BUFFER, MAX_FILE, MAX_TEXT, valid_id, safe_name
from . import network

Image.MAX_IMAGE_PIXELS=64_000_000
HEADERS={'Cache-Control':'no-store','X-Content-Type-Options':'nosniff','Referrer-Policy':'no-referrer','X-Frame-Options':'DENY',
         'Content-Security-Policy':"default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' blob:; connect-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"}

def secure(response):
    response.headers.update(HEADERS);response.force_close();return response
def response(value,status=200):return secure(web.json_response(value,status=status))

async def disk(function,*args,**kwargs):
    """Keep resource permits until the bounded worker finishes, even after disconnect."""
    task=asyncio.create_task(asyncio.to_thread(function,*args,**kwargs))
    cancelled=False
    while True:
        try:
            result=await asyncio.shield(task)
            if cancelled:raise asyncio.CancelledError()
            return result
        except asyncio.CancelledError:
            cancelled=True
            if task.done():
                if not task.cancelled():task.exception()
                raise

async def acquired_file(function,*args):
    task=asyncio.create_task(asyncio.to_thread(function,*args))
    try:return await asyncio.shield(task)
    except asyncio.CancelledError:
        resource=await task
        try:await disk(resource.close)
        finally:raise

@asynccontextmanager
async def admit(sem):
    if sem.locked():raise web.HTTPServiceUnavailable()
    await sem.acquire()
    try:yield
    finally:sem.release()

class Host:
    def __init__(self,data_dir,web_dir=None,port=8080,control_port=8081,address_provider=network.addresses,allow_test_loopback=False,ssl_context=None,store=None,lan_admin=False):
        self.store=store or Store(data_dir);self.web_dir=pathlib.Path(web_dir or pathlib.Path(__file__).resolve().parents[1]/'web')
        self.port=port;self.control_port=control_port;self.address_provider=address_provider;self.allow_test_loopback=allow_test_loopback;self.ssl_context=ssl_context
        self.pairing=Pairing();self.control=ControlAuth();self.lan_admin=lan_admin;self.sharing=False
        try:self.lan_control=RememberedOwners(self.store.directory/'owner-browsers.json') if lan_admin else ControlAuth()
        except BaseException:
            self.store.close();raise
        self.public_runner=None;self.control_runner=None;self.public_site=None;self.selected=None;self.desired=None;self.requested=False
        self.lifecycle=asyncio.Lock();self.active={};self.semaphores={k:asyncio.Semaphore(n) for k,n in dict(upload=8,download=8,feed=8,archive=2,metadata=4,thumbnail=2,pair=16).items()}
    def valid(self,client):
        return (self.control.authenticate(client.secret) is client or self.lan_admin and self.lan_control.authenticate(client.secret) is client) if client.id==HOST else self.pairing.valid(client)
    def url(self):return network.url(self.selected,self.port,'https' if self.ssl_context else 'http') if self.selected else None
    def invitation(self):return f'http://127.0.0.1:{self.control_port}/#bootstrap={self.control.invite()}'
    def lan_invitation(self):
        if not self.lan_admin or not self.public_runner:raise RuntimeError('LAN dashboard is unavailable')
        return self.url()+'/manage/#bootstrap='+self.lan_control.invite()
    def admin_action(self,client,action):
        if client is None:return action()
        with client.lock:
            if not self.valid(client):raise PermissionError('Authorization revoked')
            return action()
    async def start_control(self):
        self.control_runner=await runner_for(self.application(True));site=web.TCPSite(self.control_runner,'127.0.0.1',self.control_port)
        await site.start();self.control_port=site._server.sockets[0].getsockname()[1];return self
    async def start_public(self,address,client=None,sharing=True):
        candidates=await disk(self.address_provider)
        if address not in [x['address'] for x in candidates] or not (network.private(address) or self.allow_test_loopback and address=='127.0.0.1'):raise ValueError('Select an eligible LAN address')
        async with self.lifecycle:
            await disk(self.admin_action,client,lambda:None)
            if self.public_runner:
                if self.selected==address:
                    if self.lan_admin and sharing and not self.sharing:
                        def enable():
                            self.pairing.renew();self.sharing=True;self.requested=True;self.desired=address
                        await disk(self.admin_action,client,enable);self.store.changed()
                    return
                raise ValueError('Restart the server with --bind to change the LAN dashboard address' if self.lan_admin else 'Stop sharing before changing interfaces')
            await disk(self.admin_action,client,self.pairing.renew)
            runner=await runner_for(self.application(False,address));site=web.TCPSite(runner,address,self.port,ssl_context=self.ssl_context)
            def publish():
                self.public_runner=runner;self.public_site=site;self.port=site._server.sockets[0].getsockname()[1]
                self.selected=address;self.desired=address;self.requested=sharing;self.sharing=sharing
            try:
                await site.start()
                await disk(self.admin_action,client,publish)
            except BaseException:
                await runner.cleanup();raise
            self.store.changed()
    async def stop_public(self,manual=True,client=None,close_listener=False):
        async with self.lifecycle:
            runner=self.public_runner;close_listener=close_listener or not self.lan_admin
            owners=[c.id for c in await disk(self.pairing.list)]
            def unpublish():
                self.sharing=False
                if close_listener:self.public_runner=None;self.public_site=None;self.selected=None
                if close_listener and self.lan_admin:self.lan_control.reset()
                if manual:
                    self.requested=False
                    if close_listener:self.desired=None
                self.pairing.clear()
            await disk(self.admin_action,client,unpublish)
            await disk(self.store.cancel_all)
            if runner and close_listener:
                for protocol in runner.server.connections:
                    if protocol.transport:protocol.transport.abort()
                await runner.cleanup()
            elif runner:
                for owner in owners:runner.server.close_owner(owner)
            self.store.changed()
    async def close(self):
        await self.stop_public(close_listener=True)
        if self.control_runner:await self.control_runner.cleanup();self.control_runner=None
        await disk(self.store.close)
    async def refresh_network(self):
        current=[x['address'] for x in await disk(self.address_provider)]
        if self.selected and self.selected not in current:await self.stop_public(manual=False,close_listener=True)
        elif (self.requested or self.lan_admin) and not self.public_runner and self.desired in current:
            desired=self.desired
            try:await self.start_public(desired,sharing=self.requested)
            except OSError:pass
    async def host_state(self):
        return dict(running=self.sharing,requested=self.requested,lanAdmin=self.lan_admin,canReference=not self.lan_admin,addresses=await disk(self.address_provider),selectedAddress=self.desired,url=self.url() if self.sharing else None,pin=self.pairing.pin,expires=int(self.pairing.expires*1000),clients=[dict(id=c.id,name=c.name,address=c.address) for c in await disk(self.pairing.list)],storage=await disk(self.store.storage))
    async def revoke(self,owner,exclude=None,client=None):
        await disk(self.admin_action,client,lambda:self.pairing.revoke(owner))
        if self.public_runner:self.public_runner.server.close_owner(owner,exclude)
        await disk(self.store.cancel_owner,owner);self.store.changed()
    def application(self,control,bind_address=None):
        @web.middleware
        async def boundary(request,handler):
            try:
                port=request.transport.get_extra_info('sockname')[1]
                expected=f'127.0.0.1:{port}' if control else f'{network.host(bind_address or self.selected)}:{port}'
                scheme='http' if control or not self.ssl_context else 'https'
                if request.headers.getall('Host',[])!=[expected]:raise web.HTTPForbidden()
                if not control and not (network.private(request.remote or '') or self.allow_test_loopback and request.remote=='127.0.0.1'):raise web.HTTPForbidden()
                origin=request.headers.get('Origin')
                if origin is not None and origin!=scheme+'://'+expected:raise web.HTTPForbidden()
                if request.headers.get('Sec-Fetch-Site')=='cross-site':raise web.HTTPForbidden()
                if request.headers.get('Transfer-Encoding') or request.headers.get('Content-Encoding'):raise web.HTTPBadRequest()
                return await handler(request)
            except web.HTTPException as error:return response({'error':error.reason},error.status)
            except PermissionError:return response({'error':'This action is not permitted.'},403)
            except (ValueError,UnicodeError,KeyError,OSError):return response({'error':'Invalid request, unavailable source or storage limit.'},400)
            except asyncio.TimeoutError:return response({'error':'Request timed out.'},408)
            except Exception:return response({'error':'Could not complete the request.'},500)
        app=web.Application(middlewares=[boundary],client_max_size=MAX_FILE,handler_args={'auto_decompress':False})
        async def final_headers(request,result):
            result.headers.pop('Server',None)
            for key,value in HEADERS.items():result.headers.setdefault(key,value)
        app.on_response_prepare.append(final_headers)
        async def route_request(request):return await self.route(request,control)
        app.router.add_route('*','/{path:.*}',route_request);return app
    async def body(self,request,maximum,seconds=30):
        length=request.content_length
        if length is None or not 0<=length<=maximum:raise ValueError('Invalid body length')
        async with asyncio.timeout(seconds):return await request.content.readexactly(length)
    def authenticate(self,request,control):
        authority='local' if control else 'client'
        if control:c=self.control.authenticate(request.cookies.get('localshare_host'))
        else:
            c=self.lan_control.authenticate(request.cookies.get('localshare_admin')) if self.lan_admin else None
            if c:authority='lan'
            else:c=self.pairing.authenticate(request.cookies.get('localshare')) if self.sharing else None
        if not c:raise web.HTTPUnauthorized()
        request['authority']=authority
        request.protocol.owner=c.id
        if request.method not in ('GET','HEAD') and not equal(request.headers.get('X-CSRF-Token',''),c.csrf):raise web.HTTPForbidden()
        return c
    async def route(self,request,control):
        path=request.path;method=request.method
        if method=='GET' and path=='/' and not control and self.lan_admin and self.lan_control.authenticate(request.cookies.get('localshare_admin')):
            return secure(web.HTTPFound('/manage/'))
        assets={'/':'host.html' if control else 'index.html','/app.js':'app.js','/style.css':'style.css','/icon.svg':'icon.svg'}
        if control:assets.update({'/host.js':'host.js','/host.css':'host.css'})
        elif self.lan_admin:assets.update({'/manage/':'host.html','/host.js':'host.js','/host.css':'host.css'})
        if self.lan_admin and not control and method=='GET' and path=='/manage':return secure(web.HTTPFound('/manage/'))
        if method=='GET' and path in assets:
            data=await disk((self.web_dir/assets[path]).read_bytes)
            return secure(web.Response(body=data,content_type={'html':'text/html','js':'text/javascript','css':'text/css','svg':'image/svg+xml'}[assets[path].rsplit('.',1)[-1]]))
        if path=='/api/bootstrap' and (control or self.lan_admin) and method=='POST':
            if request.headers.get('X-LocalShare')!='1':raise web.HTTPForbidden()
            async with admit(self.semaphores['pair']):
                data=json.loads(await self.body(request,8192,5));authority=self.control if control else self.lan_control
                client=await disk(authority.bootstrap,data.get('token'))
            if not client:raise web.HTTPUnauthorized()
            result=response({'csrf':client.csrf});result.set_cookie('localshare_host' if control else 'localshare_admin',client.secret,httponly=True,samesite='Strict',path='/',secure=not control and bool(self.ssl_context),max_age=None if control else LIFETIME);return result
        if path=='/api/pair' and not control and method=='POST':
            if request.headers.get('X-LocalShare')!='1':raise web.HTTPForbidden()
            async with admit(self.semaphores['pair']):data=json.loads(await self.body(request,4096,5))
            async with self.lifecycle:
                if not self.public_runner or not self.sharing:raise web.HTTPServiceUnavailable()
                client=await disk(self.pairing.pair,data.get('code'),data.get('name','Browser'),request.remote or '')
            if not client:raise web.HTTPUnauthorized()
            self.store.changed();result=response({'csrf':client.csrf});result.set_cookie('localshare',client.secret,httponly=True,samesite='Strict',path='/',max_age=43200,secure=bool(self.ssl_context));return result
        client=self.authenticate(request,control)
        privileged=client.id==HOST
        if path.startswith('/api/host/'):
            if not privileged:raise web.HTTPNotFound()
            return await self.host_route(request,client)
        if path=='/api/state' and method=='GET':
            async with admit(self.semaphores['metadata']):
                renewed=await disk(self.lan_control.renew,client) if request['authority']=='lan' else False
                state=await disk(self.store.snapshot,client.id,int(request.query.get('page','0')))
                state.update(csrf=client.csrf,clients=len(await disk(self.pairing.list)),role='host' if privileged else 'client',encrypted=bool(self.ssl_context) and not control)
                result=response(state)
                if renewed:result.set_cookie('localshare_admin',client.secret,httponly=True,samesite='Strict',path='/',max_age=LIFETIME,secure=bool(self.ssl_context))
                return result
        if path=='/api/events' and method=='GET':return await self.events(request,client)
        if path=='/api/text' and method=='POST':
            data=await self.body(request,MAX_TEXT);text=data.decode('utf-8')
            if not text.strip():raise ValueError('Empty text')
            return await self.receive(request,client,data=data,text=text)
        if path.startswith('/api/text/') and method=='GET':
            item=self.item(path.rsplit('/',1)[-1])
            if item.get('text') is None:raise web.HTTPNotFound()
            return secure(web.Response(text=await disk(self.store.read_text,item),content_type='text/plain'))
        if path=='/api/upload' and method=='PUT':return await self.receive(request,client)
        if path.startswith('/api/file/') and method in ('GET','HEAD'):return await self.download(request,client)
        if path.startswith('/api/thumbnail/') and method=='GET':return await self.thumbnail(request)
        if path=='/api/archive' and method=='GET':return await self.archive(request,client)
        if path=='/api/items' and method=='DELETE':
            if not privileged:raise web.HTTPForbidden()
            await disk(self.store.clear,client,self.valid)
            for _,transport in list(self.active.values()):
                if transport:transport.abort()
            return response({'ok':True})
        if path.startswith('/api/items/') and method=='DELETE':
            item_id=path.rsplit('/',1)[-1]
            if not valid_id(item_id):raise ValueError('Invalid ID')
            await disk(self.store.delete,item_id,client,self.valid);return response({'ok':True})
        if path.startswith('/api/cancel/') and method=='POST':
            tid=path.rsplit('/',1)[-1];await disk(self.store.cancel,tid,client.id,client,self.valid)
            active=self.active.get(tid)
            if active and (privileged or active[0]==client.id):active[1].abort()
            return response({'ok':True})
        if path=='/api/logout' and method=='POST':
            if request['authority']=='lan':await disk(self.lan_control.invalidate,client)
            elif control:await disk(self.control.invalidate,client)
            else:await self.revoke(client.id,exclude=request.transport,client=client)
            result=response({'ok':True});result.del_cookie('localshare_admin' if request['authority']=='lan' else 'localshare_host' if control else 'localshare',path='/');return result
        raise web.HTTPNotFound()
    def item(self,item_id):
        if not valid_id(item_id):raise ValueError('Invalid ID')
        item=self.store.find(item_id)
        if not item:raise web.HTTPNotFound()
        return item
    async def host_route(self,request,client):
        path=request.path;method=request.method
        if path=='/api/host/state' and method=='GET':
            renewed=await disk(self.lan_control.renew,client) if request.get('authority')=='lan' else False
            result=response(await self.host_state())
            if renewed:result.set_cookie('localshare_admin',client.secret,httponly=True,samesite='Strict',path='/',max_age=LIFETIME,secure=bool(self.ssl_context))
            return result
        if path=='/api/host/start' and method=='POST':
            data=json.loads(await self.body(request,8192));await self.start_public(data['address'],client);return response(await self.host_state())
        if path=='/api/host/stop' and method=='POST':await self.stop_public(client=client);return response(await self.host_state())
        if path=='/api/host/renew' and method=='POST':await disk(self.admin_action,client,self.pairing.renew);self.store.changed();return response(await self.host_state())
        if path.startswith('/api/host/clients/') and method=='DELETE':await self.revoke(path.rsplit('/',1)[-1],client=client);return response({'ok':True})
        if path=='/api/host/reference' and method=='POST':
            if request.get('authority')=='lan':raise web.HTTPForbidden()
            data=json.loads(await self.body(request,8192));item=await disk(self.store.add_reference,data['path'],client,self.valid);return response(self.store.public(item,HOST))
        if path=='/api/host/qr' and method=='GET':
            if not self.sharing or not self.url():raise web.HTTPNotFound()
            def qr():
                import qrcode
                image=qrcode.make(self.url()+'/#'+self.pairing.token);out=io.BytesIO();image.save(out,format='PNG');return out.getvalue()
            return secure(web.Response(body=await disk(qr),content_type='image/png'))
        raise web.HTTPNotFound()
    async def receive(self,request,client,data=None,text=None):
        async with admit(self.semaphores['upload']):
            size=len(data) if data is not None else request.content_length
            if size is None or not 0<=size<=MAX_FILE:raise ValueError('Invalid size')
            expected=request.headers.get('X-Content-SHA256')
            if expected and not re.fullmatch('[a-fA-F0-9]{64}',expected):raise ValueError('Invalid digest')
            name=request.query.get('name','File');mime=request.headers.get('Content-Type','application/octet-stream')
            admission=asyncio.create_task(asyncio.to_thread(self.store.begin,client.id,name,mime,size,request.headers.get('X-Transfer-Id')))
            try:tid,reservation=await asyncio.shield(admission)
            except asyncio.CancelledError:
                tid,reservation=await admission
                await disk(self.store.abort,tid)
                raise
            self.active[tid]=(client.id,request.transport);file=None
            try:
                file=await acquired_file(open,self.store.directory/(reservation['item']+'.part'),'wb');digest=hashlib.sha256();left=size
                async with asyncio.timeout(6*3600):
                    while left:
                        if not self.valid(client) or reservation['cancel'].is_set():raise PermissionError('Revoked')
                        chunk=data[size-left:size-left+BUFFER] if data is not None else await asyncio.wait_for(request.content.read(min(BUFFER,left)),30)
                        if not chunk:raise ValueError('Interrupted body')
                        await disk(self.store.write,tid,file,chunk);digest.update(chunk);left-=len(chunk)
                await disk(file.flush);await disk(os.fsync,file.fileno());await disk(file.close);file=None
                checksum=digest.hexdigest()
                if expected and checksum.lower()!=expected.lower():raise ValueError('Integrity mismatch')
                item=await disk(self.store.commit,tid,client,self.valid,name,mime,client.name,checksum,text)
                return response({'ok':True} if text is not None else self.store.public(item,client.id))
            finally:
                try:
                    if file:await disk(file.close)
                finally:
                    try:await disk(self.store.abort,tid)
                    finally:self.active.pop(tid,None)
    async def write(self,response,data):await asyncio.wait_for(response.write(data),30)
    async def download(self,request,client):
        item=self.item(request.path.rsplit('/',1)[-1])
        if item.get('text') is not None:raise web.HTTPNotFound()
        range_header=request.headers.get('Range');offset=0
        if range_header:
            match=re.fullmatch(r'bytes=(\d+)-',range_header)
            if not match or int(match[1])>=item['size']:return secure(web.Response(status=416,headers={'Content-Range':f"bytes */{item['size']}"}))
            offset=int(match[1])
        async with admit(self.semaphores['download']):
            stream=await acquired_file(self.store.open,item,offset)
            tid,cancel=await disk(self.store.download_begin,client.id,item['name'],item['size']-offset);self.active[tid]=(client.id,request.transport);success=False
            result=secure(web.StreamResponse(status=206 if range_header else 200,headers={'Content-Type':'application/octet-stream','Content-Length':str(item['size']-offset),'Accept-Ranges':'bytes','Content-Disposition':"attachment; filename=download; filename*=UTF-8''"+__import__('urllib.parse',fromlist=['quote']).quote(item['name'],safe='')}))
            if request.query.get('preview')=='1' and item['mime'] in ('image/png','image/jpeg','image/webp','image/gif','image/avif'):
                result.headers['Content-Type']=item['mime'];result.headers['Content-Disposition']=result.headers['Content-Disposition'].replace('attachment;','inline;',1)
            result.headers['Content-Security-Policy']="default-src 'none'; sandbox"
            if range_header:result.headers['Content-Range']=f"bytes {offset}-{item['size']-1}/{item['size']}"
            if item.get('sha256'):result.headers['X-Content-SHA256']=item['sha256']
            try:
                await result.prepare(request)
                if request.method!='HEAD':
                    left=item['size']-offset
                    async with asyncio.timeout(6*3600):
                        while left:
                            if not self.valid(client) or cancel.is_set():raise PermissionError('Revoked or cancelled')
                            chunk=await disk(stream.read,min(BUFFER,left))
                            if not chunk:raise ValueError('Original source truncated')
                            await self.write(result,chunk);left-=len(chunk);await disk(self.store.download_progress,tid,len(chunk))
                await result.write_eof();success=True;return result
            except BaseException:
                if request.transport:request.transport.abort()
                raise
            finally:
                try:await disk(stream.close)
                finally:
                    try:await disk(self.store.download_end,tid,success)
                    finally:self.active.pop(tid,None)
    async def events(self,request,client):
        async with admit(self.semaphores['feed']):
            result=secure(web.StreamResponse(headers={'Content-Type':'text/event-stream','X-Accel-Buffering':'no'}));await result.prepare(request)
            version=-1;heartbeat=0
            try:
                while self.valid(client):
                    current=self.store.version
                    if current!=version:await self.write(result,f'data: {current}\n\n'.encode());version=current;heartbeat=0
                    elif heartbeat>=15:await self.write(result,b': heartbeat\n\n');heartbeat=0
                    await asyncio.sleep(.25);heartbeat+=.25
            except (ConnectionError,asyncio.CancelledError):pass
            return result
    async def thumbnail(self,request):
        item=self.item(request.path.rsplit('/',1)[-1])
        if item['size']>32*1024**2 or item['mime'] not in ('image/png','image/jpeg','image/webp','image/gif'):raise web.HTTPNotFound()
        async with admit(self.semaphores['thumbnail']):
            def create():
                import warnings
                with warnings.catch_warnings():
                    warnings.simplefilter('error',Image.DecompressionBombWarning)
                    with self.store.open(item) as file,Image.open(file) as image:
                        if image.width*image.height>64_000_000:raise ValueError('Image pixel limit')
                        image.draft('RGB',(512,512))
                        # PNG/GIF/WebP cannot generally downsample while decoding. Bound their
                        # intermediate image, rather than only the eventual 512px output.
                        if image.width*image.height>8_000_000:raise ValueError('Preview decode limit')
                        image.thumbnail((512,512));converted=image.convert('RGB')
                        try:
                            out=io.BytesIO();converted.save(out,format='JPEG',quality=80);data=out.getvalue()
                            if len(data)>MAX_TEXT:raise ValueError('Preview limit')
                            return data
                        finally:converted.close()
            try:data=await disk(create)
            except (OSError,ValueError,Image.DecompressionBombError,Image.DecompressionBombWarning):raise web.HTTPNotFound() from None
            return secure(web.Response(body=data,content_type='image/jpeg'))
    async def archive(self,request,client):
        ids=request.query.get('ids','').split(',')
        if not 1<=len(ids)<=100 or len(set(ids))!=len(ids):raise ValueError('Invalid archive')
        items=[self.item(i) for i in ids]
        if any(i.get('text') is not None for i in items):raise ValueError('Text is not a binary archive source')
        async with admit(self.semaphores['archive']):
            # A seekless ZIP sink sends each bounded write through one outstanding async write.
            result=secure(web.StreamResponse(headers={'Content-Type':'application/zip','Content-Disposition':'attachment; filename="LocalShare.zip"'}));await result.prepare(request)
            loop=asyncio.get_running_loop();tid,cancel=await disk(self.store.download_begin,client.id,'LocalShare.zip',sum(i['size'] for i in items));self.active[tid]=(client.id,request.transport);success=False
            class Sink:
                count=0
                def write(s,data):
                    if cancel.is_set() or not self.valid(client):raise InterruptedError('Archive cancelled')
                    if data:asyncio.run_coroutine_threadsafe(self.write(result,data),loop).result(31)
                    s.count+=len(data);return len(data)
                def tell(s):return s.count
                def flush(s):pass
            def produce():
                with zipfile.ZipFile(Sink(),'w',compression=zipfile.ZIP_STORED,allowZip64=True) as archive:
                    for n,item in enumerate(items):
                        with self.store.open(item) as source,archive.open(f'{n+1}-{safe_name(item["name"])}','w',force_zip64=True) as destination:
                            left=item['size']
                            while left:
                                if cancel.is_set() or not self.valid(client):raise InterruptedError('Archive cancelled')
                                chunk=source.read(min(BUFFER,left))
                                if not chunk:raise ValueError('Archive source truncated')
                                destination.write(chunk);left-=len(chunk);self.store.download_progress(tid,len(chunk))
            producer=asyncio.create_task(asyncio.to_thread(produce))
            try:
                async with asyncio.timeout(6*3600):await asyncio.shield(producer)
                await result.write_eof();success=True;return result
            except BaseException:
                cancel.set()
                if request.transport:request.transport.abort()
                raise
            finally:
                cancel.set()
                try:await asyncio.shield(producer)
                except BaseException:pass
                await disk(self.store.download_end,tid,success);self.active.pop(tid,None)
