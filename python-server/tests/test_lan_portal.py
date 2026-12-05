"""LAN owner authority and listener lifetime over isolated real loopback TCP."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
from urllib.parse import urlsplit
from aiohttp import ClientSession,ClientTimeout
from localshare.http import Host
import server

class LanPortalTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp=tempfile.TemporaryDirectory();self.root=Path(self.temp.name)
        self.addresses=[{'address':'127.0.0.1','name':'Isolated test'}]
        self.host=Host(self.root/'private',port=0,control_port=0,address_provider=lambda:self.addresses,
                       allow_test_loopback=True,lan_admin=True)
        await self.host.start_control();await self.host.start_public('127.0.0.1')
        self.base=self.host.url();self.local=f'http://127.0.0.1:{self.host.control_port}'
        self.session=ClientSession(timeout=ClientTimeout(total=10))
        self.link=self.host.lan_invitation();self.token=urlsplit(self.link).fragment.split('=',1)[1]
        async with self.session.post(self.base+'/api/bootstrap',json={'token':self.token},headers={'X-LocalShare':'1'}) as r:
            self.assertEqual(r.status,200);data=await r.json()
            self.owner={'Cookie':'localshare_admin='+r.cookies['localshare_admin'].value,'X-CSRF-Token':data['csrf']}
    async def asyncTearDown(self):
        await self.session.close();await self.host.close();self.temp.cleanup()
    async def client(self):
        async with self.session.post(self.base+'/api/pair',json={'code':self.host.pairing.pin,'name':'Browser'},headers={'X-LocalShare':'1'}) as r:
            self.assertEqual(r.status,200);body=await r.json()
            return {'Cookie':'localshare='+r.cookies['localshare'].value,'X-CSRF-Token':body['csrf']}
    async def test_plain_address_never_grants_owner_and_no_owner_fragment_leaks(self):
        async with self.session.get(self.base+'/',headers=self.owner,allow_redirects=False) as r:
            self.assertEqual(r.status,302);self.assertEqual(r.headers['Location'],'/manage/')
        async with self.session.get(self.base+'/',allow_redirects=False) as r:self.assertEqual(r.status,200)
        async with self.session.get(self.base+'/manage/') as r:self.assertEqual(r.status,200);self.assertNotIn(self.token,await r.text())
        for path in ['/api/state','/api/host/state']:
            async with self.session.get(self.base+path,headers={'X-Role':'host'}) as r:self.assertEqual(r.status,401)
        async with self.session.get(self.base+'/api/state',headers=self.owner) as r:self.assertEqual((await r.json())['role'],'host')
        async with self.session.get(self.base+'/api/host/state',headers=self.owner) as r:
            state=await r.json();self.assertEqual(state['url'],self.base);self.assertNotIn(self.token,json.dumps(state));self.assertFalse(state['canReference'])
    async def test_link_single_use_expired_and_other_authority_rejected(self):
        for token in [self.token,self.host.control.nonce,self.host.pairing.pin]:
            async with self.session.post(self.base+'/api/bootstrap',json={'token':token},headers={'X-LocalShare':'1'}) as r:self.assertEqual(r.status,401)
        fresh=self.host.lan_control.invite();self.host.lan_control.nonce_expires=0
        async with self.session.post(self.base+'/api/bootstrap',json={'token':fresh},headers={'X-LocalShare':'1'}) as r:self.assertEqual(r.status,401)
    async def test_loopback_and_lan_cookies_cannot_cross_authenticate(self):
        async with self.session.get(self.local+'/api/state',headers=self.owner) as r:self.assertEqual(r.status,401)
        c=self.host.control.bootstrap(self.host.control.nonce)
        async with self.session.get(self.base+'/api/state',headers={'Cookie':'localshare_host='+c.secret}) as r:self.assertEqual(r.status,401)
    async def test_client_cannot_reach_host_api_or_remove_owner_content(self):
        client=await self.client()
        async with self.session.post(self.base+'/api/text',data=b'owner item',headers=self.owner) as r:
            self.assertEqual(r.status,200)
        async with self.session.get(self.base+'/api/state',headers=self.owner) as r:item=(await r.json())['items'][0]
        for path in ['/api/host/state','/api/host/qr']:
            async with self.session.get(self.base+path,headers=client) as r:self.assertEqual(r.status,404)
        async with self.session.delete(self.base+'/api/items/'+item['id'],headers=client) as r:self.assertEqual(r.status,403)
        async with self.session.delete(self.base+'/api/items',headers=client) as r:self.assertEqual(r.status,403)
        async with self.session.post(self.base+'/api/text',data=b'client item',headers=client) as r:self.assertEqual(r.status,200)
        async with self.session.get(self.base+'/api/state',headers=client) as r:own=next(i for i in (await r.json())['items'] if i['canDelete'])
        async with self.session.delete(self.base+'/api/items/'+own['id'],headers=client) as r:self.assertEqual(r.status,200)
    async def test_owner_csrf_is_required_and_invalid_cookie_falls_back_only_to_client(self):
        client=await self.client()
        both={'Cookie':self.owner['Cookie']+'; '+client['Cookie'],'X-CSRF-Token':client['X-CSRF-Token']}
        async with self.session.delete(self.base+'/api/items',headers=both) as r:self.assertEqual(r.status,403)
        fallback={'Cookie':'localshare_admin=invalid; '+client['Cookie']}
        async with self.session.get(self.base+'/api/state',headers=fallback) as r:self.assertEqual((await r.json())['role'],'client')
        async with self.session.post(self.base+'/api/host/stop',headers={'Cookie':self.owner['Cookie']}) as r:self.assertEqual(r.status,403)
    async def test_owner_cannot_read_arbitrary_server_paths(self):
        with mock.patch.object(self.host.store,'add_reference',side_effect=AssertionError('Must not inspect path')):
            async with self.session.post(self.base+'/api/host/reference',json={'path':str(self.root/'private/index.sqlite3')},headers=self.owner) as r:self.assertEqual(r.status,403)
    async def test_persistent_cookie_and_owner_return_after_server_restart(self):
        token=self.host.lan_control.invite()
        async with self.session.post(self.base+'/api/bootstrap',json={'token':token},headers={'X-LocalShare':'1'}) as r:
            cookie=r.cookies['localshare_admin'];self.assertGreater(int(cookie['max-age']),300*86400)
            self.assertTrue(cookie['httponly']);self.assertEqual(cookie['samesite'],'Strict')
            body=await r.json();second={'Cookie':'localshare_admin='+cookie.value,'X-CSRF-Token':body['csrf']}
        client=await self.client();port=self.host.port
        await self.host.close()
        self.host=Host(self.root/'private',port=port,control_port=0,address_provider=lambda:self.addresses,
                       allow_test_loopback=True,lan_admin=True)
        await self.host.start_public('127.0.0.1')
        for headers in [self.owner,second]:
            async with self.session.get(self.base+'/api/state',headers=headers) as r:
                self.assertEqual(r.status,200);self.assertEqual((await r.json())['csrf'],headers['X-CSRF-Token'])
            async with self.session.post(self.base+'/api/text',data=b'after restart',headers=headers) as r:self.assertEqual(r.status,200)
        async with self.session.get(self.base+'/api/state',headers=client) as r:self.assertEqual(r.status,401)
        async with self.session.get(self.base+'/api/host/state') as r:self.assertEqual(r.status,401)
        async with self.session.post(self.base+'/api/logout',headers=self.owner) as r:
            self.assertEqual(r.status,200);self.assertEqual(r.cookies['localshare_admin']['max-age'],'0')
        async with self.session.get(self.base+'/api/state',headers=self.owner) as r:self.assertEqual(r.status,401)
        async with self.session.get(self.base+'/api/state',headers=second) as r:self.assertEqual(r.status,200)
    async def test_owner_cookie_renewal_is_persistent_without_poll_write_churn(self):
        from localshare.owner import RENEW_AFTER,LIFETIME
        import time
        with mock.patch.object(self.host.lan_control,'clock',return_value=time.time()+RENEW_AFTER+1):
            async with self.session.get(self.base+'/api/host/state',headers=self.owner) as r:
                self.assertEqual(r.status,200);self.assertEqual(int(r.cookies['localshare_admin']['max-age']),LIFETIME)
            async with self.session.get(self.base+'/api/state',headers=self.owner) as r:
                self.assertEqual(r.status,200);self.assertNotIn('localshare_admin',r.cookies)
        with mock.patch.object(self.host.lan_control,'clock',return_value=time.time()+2*RENEW_AFTER+2):
            async with self.session.get(self.base+'/api/state',headers=self.owner) as r:
                self.assertEqual(r.status,200);self.assertEqual(int(r.cookies['localshare_admin']['max-age']),LIFETIME)
    async def test_stop_keeps_owner_portal_and_start_reenables_same_listener(self):
        client=await self.client();runner=self.host.public_runner
        async with self.session.post(self.base+'/api/host/stop',headers=self.owner) as r:self.assertEqual(r.status,200)
        self.assertIs(self.host.public_runner,runner)
        async with self.session.get(self.base+'/api/host/state',headers=self.owner) as r:self.assertFalse((await r.json())['running'])
        async with self.session.get(self.base+'/api/state',headers=client) as r:self.assertEqual(r.status,401)
        async with self.session.post(self.base+'/api/pair',json={'code':self.host.pairing.pin},headers={'X-LocalShare':'1'}) as r:self.assertEqual(r.status,503)
        async with self.session.get(self.base+'/api/host/qr',headers=self.owner) as r:self.assertEqual(r.status,404)
        async with self.session.post(self.base+'/api/host/start',json={'address':'127.0.0.1'},headers=self.owner) as r:self.assertEqual(r.status,200)
        self.assertIs(self.host.public_runner,runner);await self.client()
    async def test_network_loss_keeps_owner_trust_and_resumes_only_selected_address(self):
        self.addresses=[];await self.host.refresh_network();self.assertIsNone(self.host.public_runner)
        self.assertIsNone(self.host.lan_control.nonce)
        self.addresses=[{'address':'127.0.0.1','name':'Recovered'}];await self.host.refresh_network()
        self.assertTrue(self.host.sharing)
        async with self.session.get(self.base+'/api/state',headers=self.owner) as r:self.assertEqual(r.status,200)
        self.assertIn('/manage/#bootstrap=',self.host.lan_invitation())
    async def test_network_loss_of_stopped_sharing_recovers_portal_without_auto_sharing(self):
        await self.host.stop_public();self.addresses=[];await self.host.refresh_network()
        self.addresses=[{'address':'127.0.0.1','name':'Recovered'}];await self.host.refresh_network()
        self.assertIsNotNone(self.host.public_runner);self.assertFalse(self.host.sharing)

class AddressSelectionTests(unittest.TestCase):
    def test_prefers_physical_ipv4_over_docker_or_bridge(self):
        values=[{'name':'br-deadbeef1234','address':'172.17.0.1'},{'name':'br0','address':'192.168.3.1'},
                {'name':'enp1s0','address':'192.168.1.20'},{'name':'enp1s0','address':'fd00::1'}]
        self.assertEqual(server.choose_address(values),'192.168.1.20')
    def test_no_public_or_loopback_fallback_and_bind_must_be_present(self):
        for values in [[],[{'name':'lo','address':'127.0.0.1'}],[{'name':'eth0','address':'8.8.8.8'}],[{'name':'br-deadbeef1234','address':'172.17.0.1'}]]:
            with self.assertRaises(server.StartupError):server.choose_address(values)
        with self.assertRaises(server.StartupError):server.choose_address([{'name':'eth0','address':'192.168.1.2'}],'192.168.1.3')

if __name__=='__main__':unittest.main()
