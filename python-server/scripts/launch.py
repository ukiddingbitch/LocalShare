"""Prepare verified project-local dependencies using the running interpreter."""
from contextlib import contextmanager
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import hashlib, importlib, json, os, platform, re, shutil, stat, struct, subprocess, sys, sysconfig, time, uuid

ROOT = Path(__file__).resolve().parents[1]
SCHEMA = 1

class LaunchError(RuntimeError):
    pass

def check_runtime():
    if sys.version_info < (3, 11):
        raise LaunchError('Python 3.11 or newer is required. Install a supported Python, then run start.cmd or sh start.sh again.')
    import asyncio, ssl
    if not hasattr(asyncio, 'timeout') or not ssl.OPENSSL_VERSION:
        raise LaunchError('This Python installation is incomplete. Repair Python with asyncio and SSL support.')

def normalize(name):
    return re.sub(r'[-_.]+', '-', name).lower()

def environment_fingerprint(lock_bytes):
    return dict(schema=SCHEMA, python=list(sys.version_info), implementation=sys.implementation.name,
                cache_tag=sys.implementation.cache_tag, soabi=sysconfig.get_config_var('SOABI'),
                extension=sysconfig.get_config_var('EXT_SUFFIX'), platform=sysconfig.get_platform(),
                machine=platform.machine().lower(), bits=struct.calcsize('P') * 8, byteorder=sys.byteorder,
                libc=list(platform.libc_ver()) if sys.platform.startswith('linux') else [],
                gil_disabled=sysconfig.get_config_var('Py_GIL_DISABLED'), debug=sysconfig.get_config_var('Py_DEBUG'),
                lock_sha256=hashlib.sha256(lock_bytes).hexdigest())

def parse_requirements(lock_path):
    expected = {}
    for line in lock_path.read_text(encoding='utf-8').replace('\\\n', ' ').splitlines():
        line = line.strip()
        if not line or line.startswith('#'): continue
        match = re.fullmatch(r'([A-Za-z0-9_.-]+)==([^\s;]+)((?:\s+--hash=sha256:[a-f0-9]{64})+)', line)
        if not match or normalize(match[1]) in expected:
            raise LaunchError('requirements.lock.txt must contain unique exact versions with SHA-256 hashes. Restore the release lock file.')
        expected[normalize(match[1])] = match[2]
    if not expected: raise LaunchError('requirements.lock.txt has no pinned dependencies. Restore the complete release.')
    return expected

def probe_dependencies(target, expected):
    # No system/user site fallback can hide a missing or incompatible local package.
    code = '''import importlib,importlib.metadata,json,pathlib,sys
p=pathlib.Path(sys.argv[1]).resolve();sys.path.insert(0,str(p));sys.dont_write_bytecode=True
expected=json.loads(sys.argv[2]);norm=lambda n:n.lower().replace('_','-').replace('.','-')
actual={norm(d.metadata['Name']):d.version for d in importlib.metadata.distributions(path=[str(p)])}
assert all(actual.get(n)==v for n,v in expected.items())
for name in expected:
 m=importlib.import_module({'pillow':'PIL','typing-extensions':'typing_extensions'}.get(name,name.replace('-','_')))
 assert pathlib.Path(m.__file__).resolve().is_relative_to(p)
from PIL import Image
import aiohttp,asyncio
assert hasattr(asyncio,'timeout')
'''
    try:
        return subprocess.run([sys.executable,'-I','-S','-c',code,str(target),json.dumps(expected)],
                              stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=30).returncode == 0
    except (OSError,subprocess.TimeoutExpired): return False

def file_manifest(directory):
    def reject_link(info):
        if stat.S_ISLNK(info.st_mode) or getattr(info,'st_reparse_tag',0) in (0xA0000003,0xA000000C):
            raise LaunchError('Dependency files must not be symbolic links or junctions. Remove .deps while LocalShare is stopped, then retry.')
    paths=[]
    def walk_error(error):raise error
    for current,dirs,names in os.walk(directory,followlinks=False,onerror=walk_error):
        for name in dirs:reject_link((Path(current)/name).lstat())
        paths.extend(Path(current)/name for name in names)
    def inspect(path):
        info=path.lstat();reject_link(info)
        if stat.S_ISREG(info.st_mode):
            digest=hashlib.sha256()
            with path.open('rb') as stream:
                for block in iter(lambda:stream.read(1024*1024),b''):digest.update(block)
            return path.relative_to(directory).as_posix(),digest.hexdigest()
        return None
    # Bound simultaneous reads to four MiB; retain complete content validation.
    with ThreadPoolExecutor(max_workers=4) as pool:
        return dict(entry for entry in pool.map(inspect,sorted(paths)) if entry is not None)

@contextmanager
def installation_lock(deps):
    with (deps/'install.lock').open('a+b') as stream:
        if stream.tell()==0:stream.write(b'0');stream.flush()
        deadline=time.monotonic()+60
        while True:
            try:
                if os.name=='nt':
                    import msvcrt
                    stream.seek(0);msvcrt.locking(stream.fileno(),msvcrt.LK_NBLCK,1)
                else:
                    import fcntl
                    fcntl.flock(stream.fileno(),fcntl.LOCK_EX|fcntl.LOCK_NB)
                break
            except OSError:
                if time.monotonic()>=deadline:raise LaunchError('Another process is preparing dependencies. Wait for it to finish, then retry.') from None
                time.sleep(.1)
        try:yield
        finally:
            if os.name=='nt':stream.seek(0);msvcrt.locking(stream.fileno(),msvcrt.LK_UNLCK,1)
            else:fcntl.flock(stream.fileno(),fcntl.LOCK_UN)

def install_dependencies(root,target):
    pip=[sys.executable,'-I','-m','pip','--isolated']
    try:check=subprocess.run(pip+['--version'],capture_output=True,timeout=30)
    except (OSError,subprocess.TimeoutExpired):raise LaunchError('Could not run pip with the selected Python. Repair Python.') from None
    if check.returncode:
        remedy=('Run py -3 -m ensurepip --upgrade, or repair the official Python installation.' if os.name=='nt' else
                'On Debian ask the administrator to install python3-pip (sudo apt install python3-pip), then run sh start.sh again.')
        raise LaunchError('pip is missing or unusable for the selected Python. '+remedy)
    lock=root/'requirements.lock.txt';expected=parse_requirements(lock)
    command=pip+['install','--disable-pip-version-check','--no-cache-dir','--no-compile','--no-user','--ignore-installed',
                 '--no-warn-script-location','--only-binary=:all:','--require-hashes','--timeout','20','--retries','2','--target',str(target),'-r',str(lock)]
    wheels=root/'wheelhouse/windows-cp312-amd64'
    offline=(sys.implementation.name=='cpython' and sys.platform=='win32' and sys.version_info[:2]==(3,12)
             and struct.calcsize('P')==8 and sysconfig.get_platform()=='win-amd64' and wheels.is_dir())
    if offline:
        available={};hashes=set(re.findall(r'--hash=sha256:([a-f0-9]{64})',lock.read_text(encoding='utf-8')))
        for wheel in wheels.glob('*.whl'):
            parts=wheel.stem.split('-')
            if len(parts)!=5 or parts[2:] not in [['cp312','cp312','win_amd64'],['py3','none','any'],['py2.py3','none','any']]:continue
            name=normalize(parts[0])
            if expected.get(name)==parts[1]:
                if hashlib.sha256(wheel.read_bytes()).hexdigest() not in hashes:
                    raise LaunchError('An offline wheel failed SHA-256 verification. Restore the release archive; no unverified package was installed.')
                available[name]=parts[1]
        offline=available==expected
    if offline:
        command+=['--no-index','--find-links',str(wheels)]
        print('Preparing verified local dependencies from the included offline wheels...',file=sys.stderr,flush=True)
    else:
        command+=['--index-url','https://pypi.org/simple']
        print('Preparing verified local dependencies from PyPI. Internet is required for this setup...',file=sys.stderr,flush=True)
    try:result=subprocess.run(command,capture_output=True,text=True,encoding='utf-8',errors='replace',timeout=300)
    except subprocess.TimeoutExpired:raise LaunchError('Dependency setup timed out. Check internet access or restore compatible offline wheels, then retry.') from None
    if result.returncode:
        details='\n'.join((result.stdout+'\n'+result.stderr).splitlines()[-12:])
        raise LaunchError('Dependency setup failed; the incomplete installation will not be used.\n'+details+
                          '\nCheck network access, free disk space and compatible wheels for this Python/ABI. Keep hash verification enabled.')

def ensure_dependencies(root=ROOT,installer=None):
    check_runtime();root=Path(root).resolve();deps=root/'.deps'
    try:
        lock=root/'requirements.lock.txt';expected=parse_requirements(lock);fingerprint=environment_fingerprint(lock.read_bytes())
        if deps.is_symlink() or deps.resolve()!=deps:raise LaunchError('.deps must be a real project-local directory, not a symbolic link or junction.')
        deps.mkdir(exist_ok=True)
        with installation_lock(deps):
            state_path=deps/'state.json'
            try:
                state=json.loads(state_path.read_text(encoding='utf-8'));name=state['generation']
                if not re.fullmatch(r'gen-[a-f0-9]{32}',name):raise ValueError('Invalid generation')
                active=deps/name
                if (state['fingerprint']==fingerprint and state['package_versions']==expected and active.is_dir()
                    and not active.is_symlink() and active.resolve().parent==deps and state['files'] and file_manifest(active)==state['files'] and probe_dependencies(active,expected)):
                    return active
            except (OSError,ValueError,KeyError,TypeError,LaunchError):pass
            # Immutable generations avoid replacing DLLs in a running process.
            staging=deps/('install-'+uuid.uuid4().hex);generation=deps/('gen-'+uuid.uuid4().hex)
            temporary=deps/('state-'+uuid.uuid4().hex+'.tmp');published=False
            try:
                staging.mkdir();(installer or install_dependencies)(root,staging);files=file_manifest(staging)
                if not files or not probe_dependencies(staging,expected):raise LaunchError('Prepared dependencies failed version/import/ABI validation. Restore compatible wheels or retry with a supported Python.')
                staging.rename(generation)
                state=dict(fingerprint=fingerprint,generation=generation.name,package_versions=expected,files=files)
                with temporary.open('w',encoding='utf-8',newline='\n') as stream:
                    json.dump(state,stream,sort_keys=True);stream.flush();os.fsync(stream.fileno())
                os.replace(temporary,state_path);published=True;return generation
            except (OSError,ValueError,subprocess.SubprocessError,RuntimeError) as error:
                if isinstance(error,LaunchError):raise
                raise LaunchError('Could not prepare local dependencies: '+str(error)) from None
            finally:
                if staging.exists():shutil.rmtree(staging)
                if temporary.exists():temporary.unlink()
                if not published and generation.exists():shutil.rmtree(generation)
    except (OSError,UnicodeError) as error:
        raise LaunchError('Cannot access the project or .deps. Extract LocalShare into a writable folder and retry. '+str(error)) from None

def activate_dependencies(target):
    target=Path(target).resolve()
    expected=parse_requirements(ROOT/'requirements.lock.txt')
    imports={'pillow':'PIL','typing-extensions':'typing_extensions'}
    names={imports.get(n,n.replace('-','_')) for n in expected}
    if 'attrs' in expected:names.add('attr')
    for name,module in tuple(sys.modules.items()):
        if name.split('.',1)[0] in names:
            origin=getattr(module,'__file__',None)
            if origin is None or not Path(origin).resolve().is_relative_to(target):
                raise LaunchError('A dependency was preloaded outside .deps. Start with start.cmd or sh start.sh for isolated startup.')
    sys.dont_write_bytecode=True
    sys.path.insert(0,str(target));sys.path.insert(0,str(ROOT));importlib.invalidate_caches()

def main():
    try:
        activate_dependencies(ensure_dependencies())
        from server import main as serve
        serve();return 0
    except LaunchError as error:
        print('LocalShare: '+str(error),file=sys.stderr,flush=True);return 1
    except KeyboardInterrupt:
        print('LocalShare setup cancelled. Run the launcher again to retry.',file=sys.stderr);return 130

if __name__=='__main__':raise SystemExit(main())
