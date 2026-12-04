"""Linux owner-only IPC for ephemeral dashboard capabilities; no token files."""
import asyncio
import errno
import hashlib
import os
from pathlib import Path
import re
import socket
import stat
import struct
import sys
from urllib.parse import urlsplit

MAX_RESPONSE = 1024


class HeadlessError(RuntimeError):
    pass


def checked_port(value):
    try:
        port = int(value)
    except (TypeError, ValueError):
        raise HeadlessError('Ports must be integers from 1 through 65535.') from None
    if isinstance(value, bool) or str(port) != str(value) or not 1 <= port <= 65535:
        raise HeadlessError('Ports must be integers from 1 through 65535.')
    return port


def validate_url(value, control_port):
    port = checked_port(control_port)
    try:
        if not isinstance(value, str) or len(value) > MAX_RESPONSE - 1 or any(ord(c) > 127 for c in value):
            raise ValueError()
        parsed = urlsplit(value)
        if (parsed.scheme != 'http' or parsed.netloc != f'127.0.0.1:{port}'
                or parsed.path != '/' or parsed.query
                or not re.fullmatch(r'bootstrap=[A-Za-z0-9_-]{20,128}', parsed.fragment)
                or value != f'http://127.0.0.1:{port}/#{parsed.fragment}'):
            raise ValueError()
    except (ValueError, TypeError):
        raise HeadlessError('The SSH helper returned an invalid dashboard invitation; no browser was opened.') from None
    return value


def default_data_dir():
    if os.name == 'nt':
        return Path(os.environ.get('LOCALAPPDATA', Path.home() / 'AppData/Local')) / 'LocalSharePython/shared'
    return Path(os.environ.get('XDG_DATA_HOME', Path.home() / '.local/share')) / 'localshare-python/shared'


def _uid():
    if not sys.platform.startswith('linux') or not hasattr(os, 'getuid') or not hasattr(socket, 'SO_PEERCRED'):
        raise HeadlessError('Private headless control requires Linux with SO_PEERCRED. Use the local graphical launcher on this platform.')
    return os.getuid()


def _runtime_directory(uid):
    # Stable across desktop and SSH login environments; contains no capabilities.
    return Path('/tmp') / f'localshare-{uid}'


def socket_path(data_dir, control_port):
    port = checked_port(control_port)
    uid = _uid()
    identity = str(Path(data_dir).expanduser().resolve()) + '\0' + str(port)
    name = hashlib.sha256(identity.encode('utf-8')).hexdigest()[:24]
    return _runtime_directory(uid) / f'control-{name}.sock'


def _private_directory(directory, uid, create=False):
    if create:
        try:
            directory.mkdir(mode=0o700)
        except FileExistsError:
            pass
    info = directory.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != uid or stat.S_IMODE(info.st_mode) != 0o700:
        raise HeadlessError('The private control directory is not an owner-only real directory. Correct its ownership/permissions before retrying.')


def _peer_uid(connection):
    credentials = connection.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize('=iII'))
    return struct.unpack('=iII', credentials)[1]


async def _serve_request(reader, writer, invitation, uid, control_port, closing):
    try:
        peer = writer.get_extra_info('socket')
        if peer is None or _peer_uid(peer) != uid or closing():
            return
        # A half-close terminates the single bounded request. An eighth byte is
        # always rejected; a peer holding an incomplete request has two seconds.
        try:
            request = await asyncio.wait_for(reader.readexactly(8), 2)
        except asyncio.IncompleteReadError as error:
            request = error.partial
        if request != b'INVITE\n' or closing():
            return
        value = validate_url(invitation(), control_port)
        writer.write(value.encode('ascii') + b'\n')
        await asyncio.wait_for(writer.drain(), 2)
    except Exception:
        # Capability callback exceptions and hostile input must not reach logs.
        pass
    finally:
        try:
            writer.close()
            await asyncio.wait_for(writer.wait_closed(), 1)
        except (OSError, RuntimeError, asyncio.TimeoutError):
            pass


def _remove_matching_socket(path, identity):
    try:
        info = path.lstat()
        if stat.S_ISSOCK(info.st_mode) and (info.st_dev, info.st_ino) == identity:
            path.unlink()
    except FileNotFoundError:
        pass


class Channel:
    def __init__(self, server, path, identity, descriptor, state, tasks):
        self.server = server
        self.path = path
        self.identity = identity
        self.descriptor = descriptor
        self.state = state
        self.tasks = tasks

    async def close(self):
        if self.state['closed']:
            return
        self.state['closed'] = True
        try:
            self.server.close()
            pending = list(self.tasks)
            for task in pending:
                task.cancel()
            await self.server.wait_closed()
            await asyncio.gather(*pending, return_exceptions=True)
        finally:
            try:
                _remove_matching_socket(self.path, self.identity)
            finally:
                os.close(self.descriptor)


async def start_control_channel(invitation_callable, data_dir, control_port):
    uid = _uid()
    path = socket_path(data_dir, control_port)
    descriptor = None
    try:
        _private_directory(path.parent, uid, create=True)
        import fcntl
        descriptor = os.open(path.with_suffix('.lock'), os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW | os.O_CLOEXEC, 0o600)
        info = os.fstat(descriptor)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != uid or stat.S_IMODE(info.st_mode) != 0o600:
            raise HeadlessError('The control endpoint lock has unsafe ownership or permissions.')
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            raise HeadlessError('Another LocalShare process already owns this control endpoint.') from None
        try:
            info = path.lstat()
        except FileNotFoundError:
            info = None
        if info is not None:
            if not stat.S_ISSOCK(info.st_mode) or info.st_uid != uid:
                raise HeadlessError('An unrelated file occupies the private control endpoint; it was not removed.')
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as check:
                check.settimeout(.5)
                result = check.connect_ex(str(path))
            if result != errno.ECONNREFUSED:
                raise HeadlessError('The existing control endpoint is active or cannot be safely replaced.')
            _remove_matching_socket(path, (info.st_dev, info.st_ino))
        state = {'closed': False}
        tasks = set()

        async def handler(reader, writer):
            task = asyncio.current_task()
            tasks.add(task)
            try:
                await _serve_request(reader, writer, invitation_callable, uid, control_port, lambda: state['closed'])
            finally:
                tasks.discard(task)

        # Binding ourselves fails if a replacement appeared. Passing path= to
        # asyncio could silently unlink an existing socket before binding.
        listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        identity = None
        try:
            listener.bind(str(path))
            info = path.lstat()
            identity = (info.st_dev, info.st_ino)
            path.chmod(0o600)
            listener.setblocking(False)
            options = dict(sock=listener, limit=128)
            if sys.version_info >= (3, 13):
                options['cleanup_socket'] = False
            server = await asyncio.start_unix_server(handler, **options)
            listener = None  # Ownership transferred to asyncio.
        except BaseException:
            if listener is not None:
                listener.close()
            if identity is not None:
                _remove_matching_socket(path, identity)
            raise
        channel = Channel(server, path, identity, descriptor, state, tasks)
        descriptor = None
        return channel
    except HeadlessError:
        raise
    except (OSError, ValueError):
        raise HeadlessError('Could not create the private headless control endpoint. Check the owner-only /tmp directory and retry.') from None
    finally:
        if descriptor is not None:
            os.close(descriptor)
