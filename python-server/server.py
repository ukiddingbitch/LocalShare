"""Launch the loopback-only browser control UI; sharing starts only through that UI."""
if __name__ == '__main__':
    # Direct invocation uses the same local dependency preparation as launchers.
    from scripts.launch import main as launch
    raise SystemExit(launch())

import argparse
import asyncio
import concurrent.futures
import logging
import os
import pathlib
import signal
import ssl
import sys
import threading
import webbrowser
from localshare.http import Host
from localshare import network
from scripts.headless import HeadlessError, start_control_channel

def default_data_dir():
    if os.name=='nt':return pathlib.Path(os.environ.get('LOCALAPPDATA',pathlib.Path.home()/'AppData/Local'))/'LocalSharePython/shared'
    return pathlib.Path(os.environ.get('XDG_DATA_HOME',pathlib.Path.home()/'.local/share'))/'localshare-python/shared'

async def serve(args):
    loop=asyncio.get_running_loop();loop.set_default_executor(concurrent.futures.ThreadPoolExecutor(max_workers=8,thread_name_prefix='localshare-io'))
    tls=None
    if bool(args.cert)!=bool(args.key):raise ValueError('Provide both --cert and --key')
    if args.cert:tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);tls.minimum_version=ssl.TLSVersion.TLSv1_2;tls.load_cert_chain(args.cert,args.key)
    host=Host(args.data_dir,port=args.port,control_port=args.control_port,ssl_context=tls)
    await host.start_control();stop=asyncio.Event()
    headless=args.headless or (os.name!='nt' and not (os.environ.get('DISPLAY') or os.environ.get('WAYLAND_DISPLAY')))
    channel=None
    if headless:
        try:channel=await start_control_channel(host.invitation,args.data_dir,host.control_port)
        except HeadlessError:
            await host.close();raise
    def interrupt(*_):loop.call_soon_threadsafe(stop.set)
    signal.signal(signal.SIGINT,interrupt)
    if hasattr(signal,'SIGTERM'):signal.signal(signal.SIGTERM,interrupt)
    def reopen():
        if not stop.is_set():
            if headless:
                print('Headless control: on your browser computer run python scripts/open_remote.py USER@HOST REMOTE_PROJECT. Use matching --control-port and --data-dir if customized. No privileged URL is printed.',flush=True)
                return
            try:opened=webbrowser.open(host.invitation())
            except webbrowser.Error:opened=False
            if not opened:print('The browser could not be opened. Check your default browser, then press Enter here to retry.',flush=True)
    if not args.no_browser:reopen()
    print(f'LocalShare control is ready on http://127.0.0.1:{host.control_port}/. Sharing is stopped.')
    print('Press Enter to reopen the control browser; Ctrl+C stops the process.')
    def console():
        while not stop.is_set():
            line=sys.stdin.readline()
            if not line:return
            loop.call_soon_threadsafe(reopen)
    threading.Thread(target=console,daemon=True,name='localshare-console').start()
    async def monitor():
        while not stop.is_set():
            await asyncio.sleep(2)
            await host.refresh_network()
    task=asyncio.create_task(monitor())
    try:await stop.wait()
    finally:
        task.cancel();await asyncio.gather(task,return_exceptions=True)
        try:
            if channel:await channel.close()
        finally:await host.close()

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--no-browser',action='store_true');parser.add_argument('--port',type=int,default=8080);parser.add_argument('--control-port',type=int,default=8081)
    parser.add_argument('--headless',action='store_true',help='Use owner-only Debian control handoff and an SSH browser helper; automatically selected without DISPLAY/WAYLAND_DISPLAY.')
    parser.add_argument('--data-dir',type=pathlib.Path,default=default_data_dir());parser.add_argument('--cert');parser.add_argument('--key')
    args=parser.parse_args()
    if any(not 1<=p<=65535 for p in (args.port,args.control_port)):parser.error('Ports must be1..65535')
    # No access log or exception body may expose invitation/session/private request values.
    logging.getLogger('aiohttp.access').disabled=True
    try:asyncio.run(serve(args))
    except OSError as error:
        if error.errno in (48,98,10048) or getattr(error,'winerror',None)==10048:
            raise SystemExit('LocalShare control port is already in use. Close the existing LocalShare server or choose another --control-port.') from None
        raise SystemExit('LocalShare could not start. Check workspace access, TLS configuration and available ports.') from None
    except HeadlessError as error:raise SystemExit('LocalShare headless control: '+str(error)) from None
    except RuntimeError as error:
        if 'owns this workspace' in str(error):raise SystemExit('Another LocalShare server already owns this workspace. Use its terminal or stop it before starting again.') from None
        raise SystemExit('LocalShare could not start. Check ports, workspace access and configuration.') from None
    except ValueError:raise SystemExit('LocalShare configuration is invalid. Check ports and provide both --cert and --key when using TLS.') from None

if __name__=='__main__':main()
