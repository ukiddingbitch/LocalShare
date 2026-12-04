"""Private process-control fixture for actual browser/TCP checks. Never persist its stdout."""
import asyncio,json,pathlib,sys,tempfile
ROOT=pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT))
from scripts.launch import ensure_dependencies,activate_dependencies
activate_dependencies(ensure_dependencies(ROOT))
from localshare.http import Host
async def main():
    with tempfile.TemporaryDirectory(prefix='localshare-python-browser-') as directory:
        root=pathlib.Path(directory);original=root/'Browser original.bin';original.write_bytes(bytes(range(251))*100)
        host=Host(root/'private',web_dir=ROOT/'web',port=0,control_port=0,address_provider=lambda:[{'address':'127.0.0.1','name':'Isolated browser test'}],allow_test_loopback=True)
        try:
            await host.start_control();await host.start_public('127.0.0.1')
            print(json.dumps({'control':host.invitation(),'public':host.url(),'pin':host.pairing.pin,'original':str(original)}),flush=True)
            while True:
                line=await asyncio.to_thread(sys.stdin.readline)
                if not line or line.strip()=='stop':break
                if line.strip()=='metadata':print(json.dumps({'public':host.url(),'pin':host.pairing.pin}),flush=True)
                elif line.strip()=='reopen':print(json.dumps({'control':host.invitation()}),flush=True)
        finally:await host.close()
asyncio.run(main())
