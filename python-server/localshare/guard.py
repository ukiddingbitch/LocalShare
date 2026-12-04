"""Pinned aiohttp 3.14.5 protocol adapter; aiohttp remains the only HTTP parser."""
import asyncio
import logging
from collections import OrderedDict
from aiohttp import web
from aiohttp.web_protocol import RequestHandler
from aiohttp.web_server import Server

PROTOCOL_LOG=logging.getLogger('localshare.protocol')
PROTOCOL_LOG.addHandler(logging.NullHandler());PROTOCOL_LOG.propagate=False

class GuardHandler(RequestHandler):
    def __init__(self,*args,**kwargs):
        super().__init__(*args,**kwargs);self.header=bytearray();self.header_done=False;self.deadline=None;self.owner=None
    def connection_made(self,transport):
        self.guard_manager=self._manager
        super().connection_made(transport)
        manager=self.guard_manager
        while len(manager.pending)>=16:
            old,_=manager.pending.popitem(last=False)
            if old.transport:old.transport.abort()
        manager.pending[self]=None
        self.deadline=self._loop.call_later(5,self.expire)
        if len(manager.connections)>48:transport.abort()
    def expire(self):
        if not self.header_done and self.transport:self.transport.abort()
    def data_received(self,data):
        if not self.header_done:
            self.header.extend(data[:max(0,8193-len(self.header))])
            marker=self.header.find(b'\r\n\r\n')
            if marker>=0:
                if marker+4>8192:self.expire();return
                self.header_done=True;self.header.clear();self.guard_manager.pending.pop(self,None)
                if self.deadline:self.deadline.cancel()
            elif len(self.header)>8192:self.expire();return
        super().data_received(data)
    def connection_lost(self,exc):
        if self.deadline:self.deadline.cancel()
        if hasattr(self,'guard_manager'):self.guard_manager.pending.pop(self,None)
        super().connection_lost(exc)
    def handle_error(self,request,status=500,exc=None,message=None):
        # Protocol errors must not reflect raw request bytes, secrets or runtime versions.
        if request.writer.output_size:raise ConnectionError('Response already started')
        result=web.Response(status=status,text='Request rejected.',headers={'Server':'LocalShare','Cache-Control':'no-store','X-Content-Type-Options':'nosniff','Content-Security-Policy':"default-src 'none'; frame-ancestors 'none'"})
        result.force_close();return result

class GuardServer(Server):
    def __init__(self,*args,**kwargs):super().__init__(*args,**kwargs);self.pending=OrderedDict()
    def __call__(self):return GuardHandler(self,loop=self._loop,**self._kwargs)
    def close_owner(self,owner,exclude=None):
        for protocol in self.connections:
            if protocol.owner==owner and protocol.transport and protocol.transport is not exclude:protocol.transport.abort()

class GuardRunner(web.AppRunner):
    async def _make_server(self):
        original=await super()._make_server()
        return GuardServer(original.request_handler,request_factory=original.request_factory,loop=original._loop,
                           handler_cancellation=True,**original._kwargs)

async def runner_for(app):
    runner=GuardRunner(app,access_log=None,shutdown_timeout=2,max_line_size=8190,max_field_size=8190,
                       max_headers=64,auto_decompress=False,keepalive_timeout=5,logger=PROTOCOL_LOG)
    await runner.setup();return runner
