"""Open a headless Linux host dashboard through a private authenticated SSH tunnel."""
import argparse
from pathlib import Path
import queue
import re
import shlex
import shutil
import subprocess
import sys
import threading
import webbrowser

if __package__:
    from .control_link import HeadlessError, MAX_RESPONSE, checked_port, validate_url
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from control_link import HeadlessError, MAX_RESPONSE, checked_port, validate_url


def validate_host(host):
    if not isinstance(host, str) or len(host) > 255 or not re.fullmatch(r'(?:[A-Za-z_][A-Za-z0-9_.-]*@)?[A-Za-z0-9_][A-Za-z0-9_.-]*', host):
        raise HeadlessError('Use an SSH host or user@host without options, whitespace, ports or shell metacharacters. Set --ssh-port separately.')
    return host


def _remote_path(value):
    if not isinstance(value, str) or not value or value.startswith('~') or any(ord(c) < 32 for c in value):
        raise HeadlessError('Use a remote absolute path or a path relative to the SSH home directory, without a tilde or control characters.')
    return value


def ssh_command(host, remote_project, control_port=8081, ssh_port=22, data_dir=None):
    host = validate_host(host)
    control_port = checked_port(control_port)
    ssh_port = checked_port(ssh_port)
    remote_project = _remote_path(remote_project)
    helper = ['python3', '-I', '-S', 'scripts/control_link.py', '--pipe', '--wait', '--control-port', str(control_port)]
    if data_dir is not None:
        data_dir = _remote_path(data_dir)
        if not data_dir.startswith('/'):
            raise HeadlessError('A custom remote --data-dir must be an absolute Linux path matching the running host.')
        helper += ['--data-dir', data_dir]
    remote = 'cd -- ' + shlex.quote(remote_project) + ' && exec ' + shlex.join(helper)
    return ['ssh', '-T', '-o', 'ExitOnForwardFailure=yes',
            '-o', 'ControlMaster=no', '-o', 'ControlPath=none', '-o', 'ControlPersist=no',
            '-o', 'ForkAfterAuthentication=no', '-o', 'StdinNull=no', '-p', str(ssh_port),
            '-L', f'127.0.0.1:{control_port}:127.0.0.1:{control_port}', '--', host, remote]


def _invitation_line(process):
    result = queue.Queue(maxsize=1)

    def read():
        try:
            result.put(process.stdout.readline(MAX_RESPONSE + 1))
        except OSError:
            result.put(b'')

    threading.Thread(target=read, daemon=True, name='localshare-ssh-response').start()
    try:
        value = result.get(timeout=30)
    except queue.Empty:
        raise HeadlessError('SSH dashboard handoff timed out. Check authentication, the remote project path and the running host.') from None
    if not value or len(value) > MAX_RESPONSE or not value.endswith(b'\n'):
        raise HeadlessError('SSH did not return a bounded dashboard invitation. Check authentication and the running host.')
    try:
        return value[:-1].decode('ascii')
    except UnicodeError:
        raise HeadlessError('SSH returned an invalid dashboard response.') from None


def _close_tunnel(process):
    try:
        if process.stdin:
            process.stdin.close()
        process.wait(timeout=2)
    except (OSError, subprocess.TimeoutExpired):
        try:
            process.terminate()
        except OSError:
            pass
        try:
            process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            try:
                process.kill()
            except OSError:
                pass
            process.wait()
    finally:
        if process.stdout:
            try:
                process.stdout.close()
            except OSError:
                pass


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('host', help='SSH host or user@host; normal SSH authentication and host-key verification are retained.')
    parser.add_argument('remote_project', help='Absolute project path or path relative to the SSH user home directory.')
    parser.add_argument('--control-port', type=int, default=8081)
    parser.add_argument('--ssh-port', type=int, default=22)
    parser.add_argument('--data-dir', help='Absolute remote data directory, if the host uses a custom --data-dir.')
    args = parser.parse_args(argv)
    process = None
    try:
        command = ssh_command(args.host, args.remote_project, args.control_port, args.ssh_port, args.data_dir)
        executable = shutil.which('ssh')
        if executable is None:
            raise HeadlessError('OpenSSH client is required on this graphical computer. Install the OS OpenSSH client, then retry.')
        command[0] = executable
        # SSH stderr remains attached for normal password/host-key prompts; only
        # the capability-bearing stdout is captured and never displayed/logged.
        process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        value = validate_url(_invitation_line(process), args.control_port)
        if process.poll() is not None:
            raise HeadlessError('The SSH tunnel ended before the dashboard could open.')
        try:
            opened = webbrowser.open(value)
        except webbrowser.Error:
            opened = False
        if not opened:
            raise HeadlessError('No graphical browser could be opened. Run this helper on a trusted graphical computer with a default browser.')
        print('Authenticated dashboard opened through SSH. Keep this terminal open; Ctrl+C closes the tunnel.', flush=True)
        code = process.wait()
        if code:
            raise HeadlessError('The SSH tunnel ended. Check connectivity and rerun the helper to obtain a new one-use invitation.')
        return 0
    except HeadlessError as error:
        print('LocalShare: ' + str(error), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print('LocalShare: SSH tunnel closed.', file=sys.stderr)
        return 0
    except OSError:
        print('LocalShare: SSH could not start or the tunnel closed unexpectedly.', file=sys.stderr)
        return 1
    finally:
        if process is not None:
            _close_tunnel(process)


if __name__ == '__main__':
    raise SystemExit(main())
