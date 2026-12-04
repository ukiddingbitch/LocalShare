"""Private SSH-pipe handoff of a one-use loopback dashboard invitation."""
import argparse
import os
from pathlib import Path
import socket
import stat
import sys

if __package__:
    from .headless import HeadlessError, MAX_RESPONSE, _peer_uid, _private_directory, _uid, checked_port, default_data_dir, socket_path, validate_url
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from headless import HeadlessError, MAX_RESPONSE, _peer_uid, _private_directory, _uid, checked_port, default_data_dir, socket_path, validate_url


def get_invitation(data_dir, control_port):
    uid = _uid()
    path = socket_path(data_dir, control_port)
    try:
        _private_directory(path.parent, uid)
        info = path.lstat()
        if not stat.S_ISSOCK(info.st_mode) or info.st_uid != uid or stat.S_IMODE(info.st_mode) != 0o600:
            raise HeadlessError('The private control endpoint has unsafe ownership or permissions.')
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
            connection.settimeout(4)
            connection.connect(str(path))
            if _peer_uid(connection) != uid:
                raise HeadlessError('The control endpoint belongs to another OS user.')
            connection.sendall(b'INVITE\n')
            connection.shutdown(socket.SHUT_WR)
            response = bytearray()
            while True:
                block = connection.recv(MAX_RESPONSE + 1 - len(response))
                if not block:
                    break
                response.extend(block)
                if len(response) > MAX_RESPONSE:
                    raise HeadlessError('The private control response exceeded its limit.')
        if not response.endswith(b'\n') or response.count(b'\n') != 1:
            raise HeadlessError('The private control response was invalid.')
        return validate_url(response[:-1].decode('ascii'), control_port)
    except HeadlessError:
        raise
    except (OSError, UnicodeError):
        raise HeadlessError('The private control channel is unavailable. Start LocalShare as the same OS user and match --data-dir and --control-port.') from None


def private_pipe(stream):
    try:
        return stat.S_ISFIFO(os.fstat(stream.fileno()).st_mode) or stat.S_ISSOCK(os.fstat(stream.fileno()).st_mode)
    except (OSError, ValueError, AttributeError):
        return False


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--control-port', type=int, default=8081)
    parser.add_argument('--data-dir', type=Path, default=default_data_dir())
    parser.add_argument('--pipe', action='store_true', help='Return the invitation only to a private SSH pipe, never a terminal or file.')
    parser.add_argument('--wait', '--hold', dest='wait', action='store_true', help='Keep the SSH tunnel alive until its private input closes.')
    args = parser.parse_args(argv)
    try:
        checked_port(args.control_port)
        if sys.version_info < (3, 11):
            raise HeadlessError('Python 3.11 or newer is required for LocalShare helpers.')
        if not args.pipe or not private_pipe(sys.stdout) or sys.stdin.isatty():
            raise HeadlessError('Use open_remote.py from a trusted graphical computer. Invitations are returned only through an explicit private SSH pipe.')
        value = get_invitation(args.data_dir, args.control_port)
        sys.stdout.write(value + '\n')
        sys.stdout.flush()
        if args.wait:
            while sys.stdin.buffer.read(1024):
                pass
        return 0
    except HeadlessError as error:
        print('LocalShare: ' + str(error), file=sys.stderr)
        return 1
    except (OSError, KeyboardInterrupt):
        print('LocalShare: private control handoff closed.', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
