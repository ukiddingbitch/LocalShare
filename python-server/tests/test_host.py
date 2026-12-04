import asyncio
import hashlib
import json
import pathlib
import tempfile
import threading
import unittest
import uuid
import io
import zipfile
from unittest import mock
from PIL import Image
from localshare.auth import Pairing,Client,HOST
from aiohttp import ClientSession, ClientTimeout
from localshare.http import Host
from localshare.store import Store,MAX_FILE

WEB=pathlib.Path(__file__).resolve().parents[1]/'web'

class TCPTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp=tempfile.TemporaryDirectory();self.root=pathlib.Path(self.temp.name)
        self.host=Host(self.root/'shared',web_dir=WEB,port=0,control_port=0,address_provider=lambda:[dict(address='127.0.0.1',name='Test')],allow_test_loopback=True)
        await self.host.start_control();self.session=ClientSession(timeout=ClientTimeout(total=15))
        self.control=f'http://127.0.0.1:{self.host.control_port}'
        async with self.session.post(self.control+'/api/bootstrap',json={'token':self.host.control.nonce},headers={'X-LocalShare':'1'}) as r:
            self.assertEqual(r.status,200);data=await r.json();self.admin={'Cookie':'localshare_host='+r.cookies['localshare_host'].value,'X-CSRF-Token':data['csrf']}
        await self.host.start_public('127.0.0.1');self.public=self.host.url()
    async def asyncTearDown(self):
        await self.session.close();await self.host.close();self.temp.cleanup()
    async def pair(self,name='Browser'):
        async with self.session.post(self.public+'/api/pair',json={'code':self.host.pairing.pin,'name':name},headers={'X-LocalShare':'1'}) as r:
            self.assertEqual(r.status,200);data=await r.json()
            return {'Cookie':'localshare='+r.cookies['localshare'].value,'X-CSRF-Token':data['csrf']}
    async def upload(self,headers,data=b'payload',name='a.bin'):
        async with self.session.put(self.public+'/api/upload?name='+name,data=data,headers=headers) as r:
            self.assertEqual(r.status,200);return await r.json()

    async def test_authority_csrf_host_and_bootstrap(self):
        c=await self.pair()
        for base,headers in [(self.public,self.admin),(self.control,c)]:
            async with self.session.get(base+'/api/state',headers=headers) as r:self.assertEqual(r.status,401)
        async with self.session.post(self.control+'/api/bootstrap',json={'token':'0'*64},headers={'X-LocalShare':'1'}) as r:self.assertEqual(r.status,401)
        async with self.session.post(self.public+'/api/text',data=b'hello',headers={'Cookie':c['Cookie']}) as r:self.assertEqual(r.status,403)
        async with self.session.get(self.public+'/',headers={'Host':'evil.example'}) as r:self.assertEqual(r.status,403)
        async with self.session.get(self.public+'/',headers={'Origin':'https://evil.example'}) as r:self.assertEqual(r.status,403)
        async with self.session.get(self.public+'/',headers={'Sec-Fetch-Site':'cross-site'}) as r:self.assertEqual(r.status,403)
        async with self.session.get(self.public+'/host.js') as r:self.assertEqual(r.status,401)
        async with self.session.get(self.control+'/api/state',headers=self.admin) as r:
            self.assertEqual((await r.json())['role'],'host');self.assertNotIn('Server',r.headers)

    async def test_same_ip_ownership_delete_and_host_clear(self):
        a=await self.pair('A');b=await self.pair('B');item=await self.upload(a)
        async with self.session.delete(self.public+'/api/items/'+item['id'],headers=b) as r:self.assertEqual(r.status,403)
        async with self.session.get(self.public+'/api/state',headers=b) as r:
            state=await r.json();self.assertEqual(state['clients'],2);self.assertFalse(state['items'][0]['canDelete'])
            text=json.dumps(state);self.assertNotIn('_owner',text);self.assertNotIn('_reference',text);self.assertNotIn(str(self.root),text)
        async with self.session.delete(self.public+'/api/items',headers=a) as r:self.assertEqual(r.status,403)
        async with self.session.delete(self.control+'/api/items',headers=self.admin) as r:self.assertEqual(r.status,200)
        self.assertEqual(len(self.host.store.items),0)

    async def test_eight_distinct_clients_and_limit(self):
        clients=[await self.pair(str(i)) for i in range(8)]
        self.assertEqual(len({x['Cookie'] for x in clients}),8)
        async with self.session.post(self.public+'/api/pair',json={'code':self.host.pairing.pin},headers={'X-LocalShare':'1'}) as r:self.assertEqual(r.status,401)

    async def test_range_expected_hash_full_text_and_restart(self):
        a=await self.pair();data=b'0123456789'*10000;headers=a|{'X-Content-SHA256':hashlib.sha256(data).hexdigest()};item=await self.upload(headers,data)
        async with self.session.get(self.public+'/api/file/'+item['id'],headers=a|{'Range':'bytes=70000-'}) as r:
            self.assertEqual(r.status,206);self.assertEqual(await r.read(),data[70000:]);self.assertEqual(r.headers['X-Content-SHA256'],hashlib.sha256(data).hexdigest())
        async with self.session.get(self.public+'/api/file/'+item['id'],headers=a|{'Range':'bytes=1-2'}) as r:self.assertEqual(r.status,416)
        async with self.session.put(self.public+'/api/upload',data=b'bad',headers=a|{'X-Content-SHA256':'0'*64}) as r:self.assertEqual(r.status,400)
        self.assertFalse(any(self.host.store.directory.glob('*.part')))
        text='long text '*1000
        async with self.session.post(self.public+'/api/text',data=text.encode(),headers=a) as r:self.assertEqual(r.status,200)
        async with self.session.get(self.public+'/api/state',headers=a) as r:
            state=await r.json();entry=next(i for i in state['items'] if i['text'] is not None);self.assertTrue(entry['textTruncated']);self.assertEqual(len(entry['text']),512)
        async with self.session.get(self.public+'/api/text/'+entry['id'],headers=a) as r:self.assertEqual(await r.text(),text)
        await self.host.stop_public();await self.host.start_public('127.0.0.1');self.public=self.host.url()
        async with self.session.get(self.public+'/api/state',headers=a) as r:self.assertEqual(r.status,401)

    async def test_no_copy_reference_original_survives_mutation_rejected(self):
        original=self.root/'original.bin';original.write_bytes(b'original')
        async with self.session.post(self.control+'/api/host/reference',json={'path':str(original)},headers=self.admin) as r:self.assertEqual(r.status,200);item=await r.json()
        self.assertFalse(list(self.host.store.directory.glob('*.bin')))
        async with self.session.post(self.control+'/api/host/reference',json={'path':str(self.host.store.directory/'index.sqlite3')},headers=self.admin) as r:self.assertEqual(r.status,400)
        c=await self.pair();original.write_bytes(b'changed length')
        async with self.session.get(self.public+'/api/file/'+item['id'],headers=c) as r:self.assertEqual(r.status,400)
        async with self.session.delete(self.control+'/api/items/'+item['id'],headers=self.admin) as r:self.assertEqual(r.status,200)
        self.assertTrue(original.exists())

    async def test_revocation_partial_disconnect_and_compression(self):
        c=await self.pair();client=self.host.pairing.list()[0]
        async with self.session.put(self.public+'/api/upload',data=b'a',headers=c|{'Content-Encoding':'gzip'}) as r:self.assertEqual(r.status,400)
        reader,writer=await asyncio.open_connection('127.0.0.1',self.host.port)
        tid=str(uuid.uuid4());headers=f'PUT /api/upload HTTP/1.1\r\nHost: 127.0.0.1:{self.host.port}\r\nCookie: {c["Cookie"].split("=",1)[1] if False else c["Cookie"]}\r\nX-CSRF-Token: {c["X-CSRF-Token"]}\r\nX-Transfer-Id: {tid}\r\nContent-Length: 100000\r\n\r\n'
        writer.write(headers.encode()+b'partial');await writer.drain();await asyncio.sleep(.1)
        await self.host.revoke(client.id);writer.close();await writer.wait_closed();await asyncio.sleep(.2)
        self.assertEqual(len(self.host.store.items),0);self.assertEqual(len(self.host.store.reservations),0);self.assertFalse(list(self.host.store.directory.glob('*.part')))
        async with self.session.get(self.public+'/api/state',headers=c) as r:self.assertEqual(r.status,401)

    async def test_slow_headers_preemption_fresh_get(self):
        sockets=[]
        try:
            for _ in range(24):
                reader,writer=await asyncio.open_connection('127.0.0.1',self.host.port);writer.write(b'GET / HTTP/1.1\r\nX-Slow: ');await writer.drain();sockets.append(writer)
            async with self.session.get(self.public+'/') as r:self.assertEqual(r.status,200)
            self.assertLessEqual(len(self.host.public_runner.server.pending),16)
        finally:
            for writer in sockets:writer.close()
            await asyncio.gather(*(w.wait_closed() for w in sockets),return_exceptions=True)

    async def test_zip_thumbnail_and_admin_endpoint_isolation(self):
        c=await self.pair();one=await self.upload(c,b'archive bytes','one.bin')
        image=io.BytesIO()
        with Image.new('RGB',(800,600),'green') as bitmap:bitmap.save(image,'PNG')
        two=await self.upload(c|{'Content-Type':'image/png'},image.getvalue(),'photo.png')
        async with self.session.get(self.public+'/api/thumbnail/'+two['id'],headers=c) as r:
            self.assertEqual(r.status,200)
            with Image.open(io.BytesIO(await r.read())) as thumbnail:self.assertLessEqual(max(thumbnail.size),512);self.assertEqual(thumbnail.format,'JPEG')
        async with self.session.get(self.public+'/api/archive?ids='+one['id']+','+two['id'],headers=c) as r:
            self.assertEqual(r.status,200)
            with zipfile.ZipFile(io.BytesIO(await r.read())) as archive:
                self.assertEqual(archive.read('1-one.bin'),b'archive bytes');self.assertEqual(archive.read('2-photo.png'),image.getvalue())
        async with self.session.get(self.public+'/api/host/state',headers=c) as r:self.assertEqual(r.status,404)

    async def test_absolute_header_deadline_and_header_size(self):
        reader,writer=await asyncio.open_connection('127.0.0.1',self.host.port)
        writer.write(b'GET / HTTP/1.1\r\nX: ');await writer.drain()
        self.assertEqual(await asyncio.wait_for(reader.read(1),6.5),b'');writer.close();await writer.wait_closed()
        reader,writer=await asyncio.open_connection('127.0.0.1',self.host.port)
        writer.write(b'GET / HTTP/1.1\r\nX: '+b'a'*8192);await writer.drain()
        self.assertEqual(await asyncio.wait_for(reader.read(1),2),b'');writer.close();await writer.wait_closed()

    async def test_malformed_protocol_does_not_reflect_runtime_or_input(self):
        reader,writer=await asyncio.open_connection('127.0.0.1',self.host.port)
        marker=b'private-test-marker'
        writer.write(b'GET / HTTP/1.1\r\nHost: '+f'127.0.0.1:{self.host.port}'.encode()+b'\r\nBadHeader '+marker+b'\r\n\r\n');await writer.drain()
        data=await asyncio.wait_for(reader.read(),3)
        self.assertIn(b'400',data);self.assertNotIn(marker,data);self.assertNotIn(b'Python/',data);self.assertNotIn(b'aiohttp/',data)
        writer.close();await writer.wait_closed()

    async def test_large_png_preview_rejected_before_decode_original_retained(self):
        c=await self.pair();data=io.BytesIO()
        with Image.new('RGB',(3000,3000),'white') as bitmap:bitmap.save(data,'PNG')
        item=await self.upload(c|{'Content-Type':'image/png'},data.getvalue(),'large.png')
        with mock.patch('PIL.Image.Image.load',side_effect=AssertionError('Oversized PNG must not decode')) as load:
            async with self.session.get(self.public+'/api/thumbnail/'+item['id'],headers=c) as r:self.assertEqual(r.status,404)
            load.assert_not_called()
        async with self.session.get(self.public+'/api/file/'+item['id'],headers=c) as r:
            self.assertEqual(r.status,200);self.assertEqual(hashlib.sha256(await r.read()).hexdigest(),hashlib.sha256(data.getvalue()).hexdigest())

    async def test_network_pause_resumes_only_selected_address_then_manual_stop(self):
        c=await self.pair();current=[];self.host.address_provider=lambda:list(current)
        await self.host.refresh_network()
        self.assertFalse(self.host.public_runner);self.assertTrue(self.host.requested);self.assertEqual(self.host.desired,'127.0.0.1')
        current.append(dict(address='192.168.99.99',name='Different network'))
        await self.host.refresh_network();self.assertFalse(self.host.public_runner)
        current.append(dict(address='127.0.0.1',name='Original test network'))
        await self.host.refresh_network();self.assertTrue(self.host.public_runner);self.public=self.host.url()
        async with self.session.get(self.public+'/api/state',headers=c) as r:self.assertEqual(r.status,401)
        await self.host.stop_public();await self.host.refresh_network()
        self.assertFalse(self.host.public_runner);self.assertFalse(self.host.requested);self.assertIsNone(self.host.desired)

    async def test_pending_host_reference_body_cannot_commit_after_logout(self):
        original=self.root/'host-original.bin';original.write_bytes(b'original')
        data=json.dumps({'path':str(original)}).encode();entered=asyncio.Event();original_body=self.host.body
        async def observed_body(request,maximum,seconds=30):
            if request.path=='/api/host/reference':entered.set()
            return await original_body(request,maximum,seconds)
        self.host.body=observed_body
        reader,writer=await asyncio.open_connection('127.0.0.1',self.host.control_port)
        writer.write(f'POST /api/host/reference HTTP/1.1\r\nHost: 127.0.0.1:{self.host.control_port}\r\nCookie: {self.admin["Cookie"]}\r\nX-CSRF-Token: {self.admin["X-CSRF-Token"]}\r\nContent-Length: {len(data)}\r\n\r\n'.encode()+data[:1]);await writer.drain();await asyncio.wait_for(entered.wait(),2)
        async with self.session.post(self.control+'/api/logout',headers=self.admin,data=b'') as r:self.assertEqual(r.status,200)
        writer.write(data[1:]);await writer.drain();self.assertIn(b'403',await asyncio.wait_for(reader.read(),3));writer.close();await writer.wait_closed()
        self.assertEqual(len(self.host.store.items),0);self.assertTrue(original.exists())

    async def test_admin_invalidation_while_waiting_lifecycle_cannot_stop(self):
        client=self.host.control.client;await self.host.lifecycle.acquire()
        task=asyncio.create_task(self.host.stop_public(client=client));await asyncio.sleep(.02)
        await asyncio.to_thread(self.host.control.invalidate,client);self.host.lifecycle.release()
        with self.assertRaises(PermissionError):await task
        self.assertTrue(self.host.public_runner)

    async def test_admin_invalidation_after_candidate_bind_closes_listener(self):
        from aiohttp import web
        await self.host.stop_public();client=self.host.control.client;original=web.TCPSite.start;ports=[]
        async def bind_then_lock(site):
            await original(site);ports.append(site._server.sockets[0].getsockname()[1]);await asyncio.to_thread(self.host.control.invalidate,client)
        with mock.patch.object(web.TCPSite,'start',bind_then_lock):
            with self.assertRaises(PermissionError):await self.host.start_public('127.0.0.1',client)
        self.assertFalse(self.host.public_runner)
        with self.assertRaises(OSError):await asyncio.open_connection('127.0.0.1',ports[0])

    async def test_stop_with_incomplete_pair_body_has_no_late_session(self):
        data=json.dumps({'code':self.host.pairing.pin}).encode()
        reader,writer=await asyncio.open_connection('127.0.0.1',self.host.port)
        writer.write(f'POST /api/pair HTTP/1.1\r\nHost: 127.0.0.1:{self.host.port}\r\nX-LocalShare: 1\r\nContent-Length: {len(data)}\r\n\r\n'.encode()+data[:1]);await writer.drain();await asyncio.sleep(.05)
        await self.host.stop_public()
        writer.close();await writer.wait_closed();await self.host.start_public('127.0.0.1');self.public=self.host.url()
        self.assertEqual(len(self.host.pairing.list()),0)
        async with self.session.get(self.public+'/') as r:self.assertEqual(r.status,200)

    async def test_host_clear_aborts_pending_upload_generation(self):
        c=await self.pair();reader,writer=await asyncio.open_connection('127.0.0.1',self.host.port)
        writer.write(f'PUT /api/upload HTTP/1.1\r\nHost: 127.0.0.1:{self.host.port}\r\nCookie: {c["Cookie"]}\r\nX-CSRF-Token: {c["X-CSRF-Token"]}\r\nContent-Length: 100000\r\n\r\npart'.encode());await writer.drain();await asyncio.sleep(.05)
        async with self.session.delete(self.control+'/api/items',headers=self.admin) as r:self.assertEqual(r.status,200)
        writer.close();await writer.wait_closed();await asyncio.sleep(.1)
        self.assertEqual(len(self.host.store.items),0);self.assertEqual(len(self.host.store.reservations),0)
        self.assertFalse(list(self.host.store.directory.glob('*.part')))

class StoreTests(unittest.TestCase):
    def test_quota_lease_restart_cleanup_and_virtual_large(self):
        with tempfile.TemporaryDirectory() as temp:
            root=pathlib.Path(temp);store=Store(root,quota=100,client_quota=60,headroom=0,free=lambda:10**12)
            with self.assertRaises(RuntimeError):Store(root)
            tid,reservation=store.begin('a','x','application/octet-stream',60)
            with self.assertRaises(ValueError):store.begin('a','y','application/octet-stream',1)
            with self.assertRaises(ValueError):store.begin('b','y','application/octet-stream',41)
            active=root/(reservation['item']+'.part');active.write_bytes(b'x');store.cleanup();self.assertTrue(active.exists())
            store.abort(tid);self.assertFalse(active.exists())
            orphan=root/(str(uuid.uuid4())+'.part');orphan.write_bytes(b'x');untouched=root/'not-owned.part';untouched.write_bytes(b'x');store.close();store=Store(root)
            self.assertFalse(orphan.exists());self.assertTrue(untouched.exists())
            # Sparse/physical multi-GB allocation is deliberately not used here.
            self.assertEqual(MAX_FILE,25*1024**3)
            class Virtual:
                def seek(self,offset):self.offset=offset
                def read(self,n):return b'x'*min(n,3)
            stream=Virtual()
            with mock.patch('builtins.open',return_value=stream):self.assertIs(store.open(dict(id=str(uuid.uuid4()),size=MAX_FILE,text=None),5*1024**3),stream)
            self.assertGreater(stream.offset,2**32);self.assertEqual(len(stream.read(65536)),3)
            store.close()

    def test_durable_fulltext_ownership_and_reference_restart(self):
        with tempfile.TemporaryDirectory() as temp:
            root=pathlib.Path(temp);store=Store(root/'shared');client=Client('a','s','c','A','127.0.0.1',10**12)
            text='persisted '*1000;data=text.encode();tid,r=store.begin('a','Text','text/plain',len(data))
            with open(store.directory/(r['item']+'.part'),'wb') as file:store.write(tid,file,data)
            item=store.commit(tid,client,lambda c:True,'Text','text/plain','A',hashlib.sha256(data).hexdigest(),text)
            original=root/'original';original.write_bytes(b'original');reference=store.add_reference(original);store.close()
            store=Store(root/'shared');self.assertEqual(store.read_text(store.find(item['id'])),text)
            self.assertTrue(store.public(store.find(item['id']),'a')['canDelete']);self.assertFalse(store.public(store.find(item['id']),'b')['canDelete'])
            self.assertTrue(store.public(store.find(reference['id']),HOST)['referenced']);store.clear();self.assertTrue(original.exists());store.close()

    def test_pairing_expiry_rate_limit_and_single_use_token(self):
        now=[1000];pairing=Pairing(clock=lambda:now[0]);token=pairing.token
        self.assertTrue(pairing.pair(token,'A','same-ip') is not None);self.assertTrue(pairing.pair(token,'B','same-ip') is None)
        for _ in range(10):pairing.pair('invalid','X','same-ip')
        self.assertTrue(pairing.pair(pairing.pin,'X','same-ip') is None)
        now[0]+=61;self.assertTrue(pairing.pair(pairing.pin,'B','same-ip') is not None)
        now[0]+=300;self.assertTrue(pairing.pair(pairing.pin,'C','same-ip') is None)

    def test_client_repr_redacts_secrets(self):
        c=Client('a','sensitive-session-value','sensitive-csrf-value','Name','127.0.0.1',10**12)
        rendered=repr(c);self.assertNotIn(c.secret,rendered);self.assertNotIn(c.csrf,rendered)

    def test_pending_host_clear_worker_rechecks_authorization_under_store_lock(self):
        with tempfile.TemporaryDirectory() as temp:
            root=pathlib.Path(temp);original=root/'original';original.write_bytes(b'original');store=Store(root/'shared');store.add_reference(original)
            client=Client(HOST,'session','csrf','Host','127.0.0.1',10**12);entered=threading.Event();errors=[]
            def clear():
                entered.set()
                try:store.clear(client,lambda c:not c.revoked)
                except Exception as error:errors.append(type(error))
            with store.lock:
                worker=threading.Thread(target=clear);worker.start();self.assertTrue(entered.wait(2))
                with client.lock:client.revoked=True
            worker.join(2);self.assertFalse(worker.is_alive());self.assertEqual(errors,[PermissionError]);self.assertEqual(len(store.items),1);self.assertTrue(original.exists());store.close()

if __name__=='__main__':unittest.main()
