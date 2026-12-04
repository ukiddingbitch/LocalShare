"""Mocked Unix IPC/SSH policy checks; not native Debian or SSH integration proof."""
import asyncio
from contextlib import ExitStack
import io
from pathlib import Path
import shlex
import stat
import struct
import tempfile
import types
import unittest
from unittest import mock

from scripts import control_link, headless, open_remote

TOKEN = 'synthetic_private_capability_' + 'a' * 40
URL = 'http://127.0.0.1:8081/#bootstrap=' + TOKEN


class HeadlessPolicyTests(unittest.TestCase):
    def test_only_exact_loopback_authority_and_fragment_are_accepted(self):
        self.assertEqual(control_link.validate_url(URL, 8081), URL)
        invalid = [
            URL.replace('127.0.0.1', 'localhost'),
            URL.replace('127.0.0.1', '192.168.1.1'),
            URL.replace('127.0.0.1', '127.0.0.1@attacker.invalid'),
            URL.replace(':8081', ':8082'),
            URL.replace('http:', 'https:'),
            URL.replace('/#', '/admin#'),
            URL.replace('/#', '/?next=x#'),
            URL + '\n',
            URL + '&another=value',
        ]
        for value in invalid:
            with self.subTest(value=value.split('#')[0]):
                with self.assertRaises(headless.HeadlessError) as raised:
                    control_link.validate_url(value, 8081)
                self.assertNotIn(TOKEN, str(raised.exception))

    def test_invalid_ports_never_create_an_ssh_command(self):
        for port in (0, -1, 65536, True, 'not-a-port', 8081.0):
            with self.subTest(port=port):
                with self.assertRaises(headless.HeadlessError):
                    open_remote.ssh_command('user@debian', 'LocalShare', control_port=port)
        with self.assertRaises(headless.HeadlessError):
            open_remote.ssh_command('debian', 'LocalShare', ssh_port=65536)

    def test_ssh_forwards_same_loopback_port_and_quotes_unicode_paths(self):
        project = "apps/Local Share žluťoučký's folder"
        data_dir = "/home/test/Shared dáta's folder"
        command = open_remote.ssh_command('user@debian', project, 8091, 2222, data_dir)
        self.assertEqual(command[command.index('-L') + 1], '127.0.0.1:8091:127.0.0.1:8091')
        self.assertEqual(command[command.index('-p') + 1], '2222')
        self.assertEqual(command[-2], 'user@debian')
        self.assertEqual(command[-3], '--')
        remote = shlex.split(command[-1])
        self.assertEqual(remote[:5], ['cd', '--', project, '&&', 'exec'])
        self.assertEqual(remote[5:10], ['python3', '-I', '-S', 'scripts/control_link.py', '--pipe'])
        self.assertIn('--wait', remote)
        self.assertEqual(remote[remote.index('--data-dir') + 1], data_dir)
        self.assertNotIn('StrictHostKeyChecking=no', ' '.join(command))
        for option in ('ControlMaster=no', 'ControlPath=none', 'ControlPersist=no', 'ForkAfterAuthentication=no', 'StdinNull=no'):
            self.assertIn(option, command)
        self.assertNotIn(TOKEN, ' '.join(command))

    def test_ssh_option_injection_and_ambiguous_remote_paths_are_rejected(self):
        for host in ('-oProxyCommand=anything', 'user@host;command', 'user@host name', 'user@host:2222', 'user@host/path'):
            with self.subTest(host=host):
                with self.assertRaises(headless.HeadlessError):
                    open_remote.ssh_command(host, 'LocalShare')
        for path in ('~/LocalShare', 'LocalShare\ncommand'):
            with self.assertRaises(headless.HeadlessError):
                open_remote.ssh_command('debian', path)
        with self.assertRaises(headless.HeadlessError):
            open_remote.ssh_command('debian', 'LocalShare', data_dir='relative/data')

    def test_capability_is_not_written_to_a_regular_stdout_file(self):
        errors = io.StringIO()
        with tempfile.TemporaryFile(mode='w+') as output:
            with mock.patch.object(control_link.sys, 'stdout', output), mock.patch.object(control_link.sys, 'stderr', errors), mock.patch.object(control_link, 'get_invitation', return_value=URL) as invite:
                self.assertEqual(control_link.main(['--pipe']), 1)
            output.seek(0)
            self.assertEqual(output.read(), '')
        invite.assert_not_called()
        self.assertNotIn(TOKEN, errors.getvalue())

    def test_browser_failure_closes_tunnel_without_printing_capability(self):
        process = types.SimpleNamespace(
            stdin=io.BytesIO(), stdout=io.BytesIO((URL + '\n').encode()),
            poll=mock.Mock(return_value=None), wait=mock.Mock(return_value=0),
            terminate=mock.Mock(), kill=mock.Mock(),
        )
        output, errors = io.StringIO(), io.StringIO()
        with mock.patch.object(open_remote.subprocess, 'Popen', return_value=process) as spawn, mock.patch.object(open_remote.shutil, 'which', return_value='ssh'), mock.patch.object(open_remote.webbrowser, 'open', return_value=False), mock.patch.object(open_remote.sys, 'stdout', output), mock.patch.object(open_remote.sys, 'stderr', errors):
            self.assertEqual(open_remote.main(['user@debian', 'LocalShare']), 1)
        self.assertTrue(process.stdin.closed)
        self.assertTrue(process.stdout.closed)
        self.assertNotIn(TOKEN, output.getvalue() + errors.getvalue())
        self.assertNotIn(TOKEN, ' '.join(spawn.call_args.args[0]))

    def test_browser_exception_is_redacted_and_tunnel_is_closed(self):
        process = types.SimpleNamespace(
            stdin=io.BytesIO(), stdout=io.BytesIO((URL + '\n').encode()),
            poll=mock.Mock(return_value=None), wait=mock.Mock(return_value=0),
            terminate=mock.Mock(), kill=mock.Mock(),
        )
        output, errors = io.StringIO(), io.StringIO()
        with mock.patch.object(open_remote.subprocess, 'Popen', return_value=process), mock.patch.object(open_remote.shutil, 'which', return_value='ssh'), mock.patch.object(open_remote.webbrowser, 'open', side_effect=open_remote.webbrowser.Error(TOKEN)), mock.patch.object(open_remote.sys, 'stdout', output), mock.patch.object(open_remote.sys, 'stderr', errors):
            self.assertEqual(open_remote.main(['user@debian', 'LocalShare']), 1)
        self.assertTrue(process.stdin.closed)
        self.assertTrue(process.stdout.closed)
        self.assertNotIn(TOKEN, output.getvalue() + errors.getvalue())

    def test_socket_name_is_stable_short_and_does_not_disclose_data_path(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            data = root / 'User private dáta and spaces'
            with mock.patch.object(headless, '_uid', return_value=1234), mock.patch.object(headless, '_runtime_directory', return_value=root):
                first = headless.socket_path(data, 8081)
                self.assertEqual(first, headless.socket_path(data, 8081))
                self.assertNotEqual(first, headless.socket_path(data, 8082))
            self.assertNotIn('private', first.name)
            self.assertLess(len(first.name.encode('utf-8')), 100)

    def test_private_directory_rejects_symlink_wrong_owner_and_shared_permissions(self):
        for mode, uid in ((stat.S_IFLNK | 0o700, 1234), (stat.S_IFDIR | 0o700, 9999), (stat.S_IFDIR | 0o755, 1234)):
            directory = mock.Mock()
            directory.lstat.return_value = types.SimpleNamespace(st_mode=mode, st_uid=uid)
            with self.assertRaises(headless.HeadlessError):
                headless._private_directory(directory, 1234)

    def test_socket_cleanup_never_unlinks_a_replacement_inode(self):
        path = mock.Mock()
        path.lstat.return_value = types.SimpleNamespace(st_mode=stat.S_IFSOCK | 0o600, st_dev=1, st_ino=2)
        headless._remove_matching_socket(path, (1, 3))
        path.unlink.assert_not_called()
        headless._remove_matching_socket(path, (1, 2))
        path.unlink.assert_called_once()

    def test_peer_credentials_keep_unsigned_uid_values(self):
        connection = mock.Mock()
        connection.getsockopt.return_value = struct.pack('=iII', 123, 2**31 + 42, 456)
        with mock.patch.object(headless.socket, 'SO_PEERCRED', 17, create=True):
            self.assertEqual(headless._peer_uid(connection), 2**31 + 42)


class FakeWriter:
    def __init__(self):
        self.data = bytearray()
        self.closed = False

    def get_extra_info(self, name):
        return object()

    def write(self, data):
        self.data.extend(data)

    async def drain(self):
        pass

    def close(self):
        self.closed = True

    async def wait_closed(self):
        pass


class HeadlessProtocolTests(unittest.IsolatedAsyncioTestCase):
    def mocked_startup(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        path, listener = mock.Mock(), mock.Mock()
        info = types.SimpleNamespace(st_mode=stat.S_IFSOCK | 0o600, st_uid=1234, st_dev=1, st_ino=2)
        path.lstat.side_effect = [FileNotFoundError(), info, info]
        server = types.SimpleNamespace(close=mock.Mock(), wait_closed=mock.AsyncMock())
        start = mock.AsyncMock(return_value=server)
        stack.enter_context(mock.patch.object(headless, '_uid', return_value=1234))
        stack.enter_context(mock.patch.object(headless, 'socket_path', return_value=path))
        stack.enter_context(mock.patch.object(headless, '_private_directory'))
        stack.enter_context(mock.patch.object(headless.os, 'open', return_value=12345))
        stack.enter_context(mock.patch.object(headless.os, 'fstat', return_value=types.SimpleNamespace(st_mode=stat.S_IFREG | 0o600, st_uid=1234)))
        stack.enter_context(mock.patch.object(headless.os, 'close'))
        stack.enter_context(mock.patch.object(headless.os, 'O_NOFOLLOW', 0, create=True))
        stack.enter_context(mock.patch.object(headless.os, 'O_CLOEXEC', 0, create=True))
        stack.enter_context(mock.patch.object(headless, 'socket', types.SimpleNamespace(socket=mock.Mock(return_value=listener), AF_UNIX=1, SOCK_STREAM=1)))
        stack.enter_context(mock.patch.object(headless.asyncio, 'start_unix_server', start, create=True))
        stack.enter_context(mock.patch.dict('sys.modules', {'fcntl': types.SimpleNamespace(LOCK_EX=1, LOCK_NB=2, flock=mock.Mock())}))
        return stack, path, listener, start

    async def test_unix_startup_binds_its_own_socket_instead_of_allowing_implicit_unlink(self):
        stack, path, listener, start = self.mocked_startup()
        with stack:
            channel = await headless.start_control_channel(lambda: URL, Path('synthetic-data'), 8081)
            self.assertIs(start.call_args.kwargs['sock'], listener)
            self.assertNotIn('path', start.call_args.kwargs)
            listener.bind.assert_called_once_with(str(path))
            path.chmod.assert_called_once_with(0o600)
            await channel.close()
            path.unlink.assert_called_once()

    async def test_unix_bind_failure_preserves_a_replacement_endpoint(self):
        stack, path, listener, start = self.mocked_startup()
        listener.bind.side_effect = OSError('synthetic address already in use')
        with stack:
            with self.assertRaises(headless.HeadlessError):
                await headless.start_control_channel(lambda: URL, Path('synthetic-data'), 8081)
            start.assert_not_awaited()
            path.unlink.assert_not_called()
            listener.close.assert_called_once()

    async def request(self, data, peer=1234, invitation=None, closing=False):
        reader, writer = asyncio.StreamReader(limit=128), FakeWriter()
        reader.feed_data(data)
        reader.feed_eof()
        callback = invitation or mock.Mock(return_value=URL)
        with mock.patch.object(headless, '_peer_uid', return_value=peer):
            await headless._serve_request(reader, writer, callback, 1234, 8081, lambda: closing)
        self.assertTrue(writer.closed)
        return writer, callback

    async def test_other_uid_cannot_obtain_invitation(self):
        writer, invitation = await self.request(b'INVITE\n', peer=9999)
        self.assertEqual(writer.data, b'')
        invitation.assert_not_called()

    async def test_owner_gets_one_bounded_response_and_extra_request_bytes_are_denied(self):
        writer, invitation = await self.request(b'INVITE\n')
        self.assertEqual(writer.data, (URL + '\n').encode())
        invitation.assert_called_once()
        for data in (b'INVITE\nX', b'IN', b'not-an-invite\n', b'X' * 1000):
            rejected, callback = await self.request(data)
            self.assertFalse(rejected.data)
            callback.assert_not_called()

    async def test_fragmented_invite_waits_for_half_close(self):
        reader, writer = asyncio.StreamReader(limit=128), FakeWriter()
        invitation = mock.Mock(return_value=URL)
        with mock.patch.object(headless, '_peer_uid', return_value=1234):
            task = asyncio.create_task(headless._serve_request(reader, writer, invitation, 1234, 8081, lambda: False))
            reader.feed_data(b'IN')
            await asyncio.sleep(0)
            reader.feed_data(b'VITE\n')
            await asyncio.sleep(0)
            invitation.assert_not_called()
            reader.feed_eof()
            await task
        self.assertEqual(writer.data, (URL + '\n').encode())

    async def test_callback_failure_is_redacted_and_closed_channel_never_issues_invite(self):
        output, errors = io.StringIO(), io.StringIO()
        callback = mock.Mock(side_effect=RuntimeError(TOKEN))
        with mock.patch('sys.stdout', output), mock.patch('sys.stderr', errors):
            writer, _ = await self.request(b'INVITE\n', invitation=callback)
        self.assertFalse(writer.data)
        self.assertNotIn(TOKEN, output.getvalue() + errors.getvalue())
        rejected, callback = await self.request(b'INVITE\n', closing=True)
        self.assertFalse(rejected.data)
        callback.assert_not_called()


if __name__ == '__main__':
    unittest.main()
