"""Isolated real LAN-owner browser fixture; stdout is private process IPC only."""
import asyncio
import json
from pathlib import Path
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from scripts.launch import activate_dependencies, ensure_dependencies
activate_dependencies(ensure_dependencies(ROOT))
from localshare.http import Host


async def main():
    with tempfile.TemporaryDirectory(prefix='localshare-lan-browser-') as temporary:
        root = Path(temporary)
        original = root / 'LAN original.bin'
        original.write_bytes(bytes(range(251)) * 100)
        host = Host(root / 'private', web_dir=ROOT / 'web', port=0, control_port=0,
                    address_provider=lambda: [{'address': '127.0.0.1', 'name': 'Isolated LAN browser test'}],
                    allow_test_loopback=True, lan_admin=True)
        try:
            # Existing explicit references remain readable, but LAN owner HTTP
            # cannot publish a new arbitrary server path.
            host.store.add_reference(original)
            await host.start_control()
            await host.start_public('127.0.0.1')
            print(json.dumps({'owner': host.lan_invitation(), 'public': host.url(), 'pin': host.pairing.pin,
                              'control': f'http://127.0.0.1:{host.control_port}', 'original': str(original)}), flush=True)
            while True:
                line = await asyncio.to_thread(sys.stdin.readline)
                if not line or line.strip() == 'stop':
                    break
                if line.strip() == 'metadata':
                    print(json.dumps({'public': host.url(), 'pin': host.pairing.pin}), flush=True)
                if line.strip() == 'restart':
                    port = host.port
                    await host.close()
                    host = Host(root / 'private', web_dir=ROOT / 'web', port=port, control_port=0,
                                address_provider=lambda: [{'address': '127.0.0.1', 'name': 'Isolated LAN browser test'}],
                                allow_test_loopback=True, lan_admin=True)
                    await host.start_control()
                    await host.start_public('127.0.0.1')
                    print(json.dumps({'restarted': True}), flush=True)
        finally:
            await host.close()


if __name__ == '__main__':
    try:
        asyncio.run(main())
    except Exception:
        raise SystemExit('LAN browser fixture could not start or complete.') from None
