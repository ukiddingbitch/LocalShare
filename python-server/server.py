"""Start a private-LAN sharing dashboard and print its one-use owner URL."""
if __name__ == '__main__':
    from scripts.launch import main as launch
    raise SystemExit(launch())

import argparse
import asyncio
import concurrent.futures
import logging
import os
import pathlib
import re
import signal
import ssl
import sys
import threading
import webbrowser
from localshare.http import Host
from localshare import network
from scripts.headless import HeadlessError, start_control_channel

class StartupError(RuntimeError):
    pass

def default_data_dir():
    if os.name=='nt':return pathlib.Path(os.environ.get('LOCALAPPDATA',pathlib.Path.home()/'AppData/Local'))/'LocalSharePython/shared'
    return pathlib.Path(os.environ.get('XDG_DATA_HOME',pathlib.Path.home()/'.local/share'))/'localshare-python/shared'

def choose_address(addresses, preferred=None):
    candidates=[a for a in addresses if network.private(a.get('address',''))]
    if preferred:
        if preferred not in [a['address'] for a in candidates]:raise StartupError('--bind must name an eligible private Wi-Fi/Ethernet address on this computer.')
        return preferred
    # Prefer real LAN adapters over Docker bridges, without external probes or
    # silently rebinding to a different interface after a connection loss.
    candidates=[a for a in candidates if not re.fullmatch(r'br-[0-9a-f]{12}',a.get('name','').lower())]
    if not candidates:raise StartupError('No eligible private LAN address. Connect Wi-Fi/Ethernet, then start LocalShare again.')
    candidates.sort(key=lambda a:(':' in a['address'],a.get('name','').lower().startswith('br'),a.get('name',''),a['address']))
    return candidates[0]['address']

async def serve(args):
    loop=asyncio.get_running_loop();loop.set_default_executor(concurrent.futures.ThreadPoolExecutor(max_workers=8,thread_name_prefix='localshare-io'))
    tls=None
    if bool(args.cert)!=bool(args.key):raise ValueError('Provide both --cert and --key')
    if args.cert:
        tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);tls.minimum_version=ssl.TLSVersion.TLSv1_2;tls.load_cert_chain(args.cert,args.key)
    host=Host(args.data_dir,port=args.port,control_port=args.control_port,ssl_context=tls,lan_admin=not args.local_control)
    stop=asyncio.Event();channel=None;task=None
    try:
        if args.local_control:
            await host.start_control()
            headless=args.headless or (os.name!='nt' and not (os.environ.get('DISPLAY') or os.environ.get('WAYLAND_DISPLAY')))
            if headless:channel=await start_control_channel(host.invitation,args.data_dir,host.control_port)
            def reopen():
                if stop.is_set():return
                if headless:
                    print('Local control mode: use the SSH browser helper. For direct LAN access restart without --local-control.',flush=True);return
                try:opened=webbrowser.open(host.invitation())
                except webbrowser.Error:opened=False
                if not opened:print('The browser could not be opened. Check your default browser and press Enter to retry.',flush=True)
            if not args.no_browser:reopen()
            print(f'Local control: http://127.0.0.1:{host.control_port}/. Sharing is stopped.',flush=True)
            def console():
                while not stop.is_set():
                    if not sys.stdin.readline():return
                    loop.call_soon_threadsafe(reopen)
            threading.Thread(target=console,daemon=True,name='localshare-console').start()
        else:
            address=choose_address(await asyncio.to_thread(host.address_provider),args.bind)
            await host.start_public(address)
            # Explicit foreground operator handoff. The fragment is a secret;
            # never include it in request logs, persistent files or diagnostics.
            print(host.lan_invitation(),flush=True)
        def interrupt(*_):loop.call_soon_threadsafe(stop.set)
        signal.signal(signal.SIGINT,interrupt)
        if hasattr(signal,'SIGTERM'):signal.signal(signal.SIGTERM,interrupt)
        async def monitor():
            while not stop.is_set():
                await asyncio.sleep(2)
                previous=host.public_runner
                await host.refresh_network()
                if host.lan_admin and previous is None and host.public_runner is not None:
                    print(host.lan_invitation(),flush=True)
        task=asyncio.create_task(monitor())
        await stop.wait()
    finally:
        if task:task.cancel();await asyncio.gather(task,return_exceptions=True)
        try:
            if channel:await channel.close()
        finally:await host.close()

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port',type=int,default=8080,help='Private LAN web port (default: 8080).')
    parser.add_argument('--bind',help='Optional eligible private LAN IP; normally selected automatically.')
    parser.add_argument('--local-control',action='store_true',help='Advanced legacy mode: loopback-only administration, manual Start sharing, optional SSH helper.')
    parser.add_argument('--control-port',type=int,default=8081,help='Loopback port used only with --local-control.')
    parser.add_argument('--no-browser',action='store_true',help='Do not open a browser in legacy local-control mode.')
    parser.add_argument('--headless',action='store_true',help='No local GUI; default LAN mode already needs none. SSH is used only with --local-control.')
    parser.add_argument('--data-dir',type=pathlib.Path,default=default_data_dir());parser.add_argument('--cert');parser.add_argument('--key')
    args=parser.parse_args()
    if any(not 1<=p<=65535 for p in (args.port,args.control_port)):parser.error('Ports must be 1..65535')
    logging.getLogger('aiohttp.access').disabled=True
    try:asyncio.run(serve(args))
    except StartupError as error:raise SystemExit(str(error)) from None
    except OSError as error:
        if error.errno in (48,98,10048) or getattr(error,'winerror',None)==10048:
            raise SystemExit('LocalShare web port is already in use. Stop the existing process or choose another --port (or --control-port in local-control mode).') from None
        raise SystemExit('LocalShare could not start. Check workspace access, TLS configuration and available ports.') from None
    except HeadlessError as error:raise SystemExit('LocalShare local control: '+str(error)) from None
    except RuntimeError as error:
        if 'owns this workspace' in str(error):raise SystemExit('Another LocalShare server already owns this workspace. Stop it before starting again.') from None
        raise SystemExit('LocalShare could not start. Check network and workspace access.') from None
    except ValueError:raise SystemExit('Invalid configuration. Check ports, selected LAN address and the --cert/--key pair.') from None

if __name__=='__main__':main()
