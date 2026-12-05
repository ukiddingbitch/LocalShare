"""Build deterministic public source and runtime bundles from an explicit allowlist."""
from pathlib import Path
import argparse, hashlib, json, os, re, shutil, zipfile

ROOT=Path(__file__).resolve().parents[1]
VERSION='1.0.3'
SKIP={'.git','.venv','.deps','__pycache__','.pytest_cache','.idea','build','dist','node_modules'}
TOP=['server.py','start.cmd','start.sh','requirements.txt','requirements.lock.txt','README.md','CHANGELOG.md','SECURITY.md','LICENSE','THIRD_PARTY_NOTICES.md']
RUNTIME_DIRS=['localshare','web','licenses']
SOURCE_DIRS=RUNTIME_DIRS+['tests','tools']

def selected(source=False):
    paths=[ROOT/name for name in TOP]
    paths += [ROOT/'scripts'/name for name in ['launch.py','headless.py','control_link.py','open_remote.py']]
    if source:paths += [ROOT/'scripts/package.py',ROOT/'.gitignore',ROOT/'.gitattributes']
    paths += list((ROOT/'localshare').rglob('*.py'))
    paths += list((ROOT/'licenses').rglob('*'))
    paths += [ROOT/'web'/name for name in ['index.html','app.js','style.css','icon.svg','host.html','host.js','host.css']]
    if source:
        paths += list((ROOT/'tests').rglob('test_*.py'))
        paths += [ROOT/'tests/test_lan_portal_browser.cjs']
        paths += [ROOT/'tools'/name for name in ['README.md','browser-host.cjs','browser-smoke.cjs','host_fixture.py','lan_fixture.py','package.json','package-lock.json']]
    if not source:paths += list((ROOT/'wheelhouse/windows-cp312-amd64').glob('*.whl'))
    result=[]
    for path in sorted(set(paths)):
        rel=path.relative_to(ROOT)
        if any(p in SKIP for p in rel.parts) or path.suffix.lower() in {'.pyc','.pyo','.log','.tmp','.db','.sqlite','.sqlite3','.pem','.key','.p12'}:continue
        if path.is_symlink() or not path.resolve().is_relative_to(ROOT.resolve()):raise ValueError('Distribution inputs must be project-local, without symbolic links/junction escapes: '+rel.as_posix())
        if path.is_file():result.append((path,rel.as_posix()))
    assert all(any(rel==name for _,rel in result) for name in TOP),'Required distribution file missing'
    critical=['scripts/'+n for n in ['launch.py','headless.py','control_link.py','open_remote.py']]+['web/'+n for n in ['index.html','app.js','style.css','icon.svg','host.html','host.js','host.css']]+['localshare/'+n for n in ['__init__.py','http.py','guard.py','auth.py','owner.py','store.py','network.py']]
    assert set(critical).issubset({rel for _,rel in result}),'Required launcher, server module or web asset missing'
    return result

def clean_bytes(path):
    data=path.read_bytes()
    if path.suffix in {'.py','.sh','.cmd','.md','.txt','.js','.cjs','.css','.html','.json'} or path.name in {'.gitignore','.gitattributes','LICENSE'}:
        data=data.replace(b'\r\n',b'\n')
        if path.suffix=='.cmd':data=data.replace(b'\n',b'\r\n')
    return data

def build(output):
    output=output.resolve();dist=(ROOT/'dist').resolve()
    if output==dist or not output.is_relative_to(dist):raise ValueError('Output must be a dedicated child of project/dist.')
    if output.exists():raise ValueError('Output exists. Choose a fresh directory; existing packages are preserved.')
    runtime=selected();source=selected(source=True)
    wheels=[p for p,rel in runtime if rel.endswith('.whl')]
    hashes=set(re.findall(r'--hash=sha256:([a-f0-9]{64})',(ROOT/'requirements.lock.txt').read_text()))
    assert len(wheels)==13 and all(hashlib.sha256(p.read_bytes()).hexdigest() in hashes for p in wheels),'Offline wheel/lock mismatch'
    output.mkdir(parents=True)
    source_dir=output/'source/LocalSharePython'
    for path,rel in source:
        dest=source_dir/rel;dest.parent.mkdir(parents=True,exist_ok=True);dest.write_bytes(clean_bytes(path))
    payload={rel:clean_bytes(p) for p,rel in runtime}
    manifest={rel:dict(bytes=len(data),sha256=hashlib.sha256(data).hexdigest()) for rel,data in sorted(payload.items())}
    payload['SOURCE_MANIFEST.json']=(json.dumps(manifest,sort_keys=True,indent=2)+'\n').encode()
    archive=output/f'LocalSharePython-{VERSION}.zip'
    with zipfile.ZipFile(archive,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
        for rel,data in sorted(payload.items()):
            info=zipfile.ZipInfo('LocalSharePython/'+rel,date_time=(1980,1,1,0,0,0));info.create_system=3
            info.external_attr=(0o100755 if rel.endswith('.sh') else 0o100644)<<16;info.compress_type=zipfile.ZIP_DEFLATED
            z.writestr(info,data,compresslevel=9)
    with zipfile.ZipFile(archive) as z:
        assert z.testzip() is None
        for rel,data in payload.items():assert z.read('LocalSharePython/'+rel)==data
    digest=hashlib.sha256(archive.read_bytes()).hexdigest()
    (output/'SHA256SUMS.txt').write_text(f'{digest}  {archive.name}\n',encoding='ascii')
    return dict(version=VERSION,archive=str(archive),sha256=digest,bytes=archive.stat().st_size,sourceFiles=len(source),runtimeFiles=len(runtime))

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output',type=Path,default=ROOT/'dist'/VERSION)
    args=parser.parse_args()
    try:print(json.dumps(build(args.output)))
    except (OSError,ValueError,AssertionError) as error:parser.exit(1,'Packaging failed: '+str(error)+'\n')

if __name__=='__main__':main()
