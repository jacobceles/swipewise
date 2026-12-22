"""One in-memory run owner, one new AVD. Saved evidence is never a resume token."""

import hashlib
import json
import os
import platform
import re
import shlex
import shutil
import signal
import socket
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

IMAGE = 'system-images;android-36.1;google_apis;arm64-v8a'
QEMU_NAMES = {'qemu-system-aarch64', 'qemu-system-aarch64-headless',
              'qemu-system-x86_64', 'qemu-system-x86_64-headless'}


def image_spec():
    host = (platform.system(), platform.machine())
    if host == ('Darwin', 'arm64'):
        return IMAGE, 'arm64-v8a', 'android-arm64'
    if host == ('Linux', 'x86_64'):
        return 'system-images;android-36.1;google_apis;x86_64', 'x86_64', 'android-x64'
    raise InfrastructureError('UNSUPPORTED_QUALIFICATION_HOST')


class InfrastructureError(RuntimeError):
    pass


# Hardware for a new AVD: avdmanager's defaults leave an API 36 image short of RAM, and a
# cold boot on CI then never brings adbd online (TARGET_TRANSPORT_UNAVAILABLE_OFFLINE,
# run 50906549688). GitHub's Linux runners have 4 vCPUs and 16 GB.
# The data partition holds the three test APKs and Play services' post-boot updates; a small
# one failed an install with ParcelableException (run 50961460334).
AVD_HARDWARE = {'hw.ramSize': '4096', 'hw.cpu.ncore': str(min(4, os.cpu_count() or 2)),
                'disk.dataPartition.size': '8G'}


def configure_avd(config):
    """Sets [AVD_HARDWARE] in a new AVD's config.ini, replacing any default line."""
    lines = [line for line in config.read_text().splitlines()
             if line.split('=', 1)[0].strip() not in AVD_HARDWARE]
    config.write_text('\n'.join(lines + [f'{k}={v}' for k, v in AVD_HARDWARE.items()]) + '\n')


# Fixed facts about a boot that may leave the runner: never a raw emulator log line (it
# can hold host ADB key metadata and paths), only which known markers it contains.
BOOT_MARKERS = {'kvm': r'(?i)\bkvm\b', 'adb_connected': r'Adb connected', 'boot_completed': r'Boot completed',
                'kernel_panic': r'Kernel panic', 'low_memory': r'(?i)not enough (?:memory|ram)'}


def boot_markers(log):
    """Which [BOOT_MARKERS] an emulator log shows, and how many ERROR/FATAL lines it has."""
    text = log.read_text(errors='replace') if log and log.is_file() else ''
    markers = {name: bool(re.search(pattern, text)) for name, pattern in BOOT_MARKERS.items()}
    markers['error_lines'] = len(re.findall(r'(?m)^.*\b(?:ERROR|FATAL)\b', text))
    return markers


# Output that means a command failed even with exit status 0, each with a fixed name.
FAILURE_PATTERNS = (
    ('ko', r'(?im)^\s*KO\b'), ('error', r'(?im)^\s*error\b'), ('failure', r'(?im)^\s*failure\b'),
    ('exception', r'(?im)^\s*exception\b'), ('unknown_command', r'(?im)^\s*unknown command\b'),
    ('no_activities', r'(?i)no (?:matching|running) activities'),
    ('unable_to_resolve', r'(?i)unable to resolve'), ('permission_denied', r'(?i)permission denied'))


# adb's own reasons, each with a fixed name, for a failure without an Android install code.
ADB_HINTS = (('no_service', r"Can't find service"), ('no_file', r'No such file|failed to stat'),
             ('no_space', r'(?i)not enough space|no space left'), ('broken_pipe', r'(?i)broken pipe'),
             ('transport_closed', r'(?im)connect error|:\s*closed\s*$'), ('timed_out', r'(?i)timed out'),
             ('device_gone', r'device offline|no devices/emulators found|device \S+ not found'))


def failure_hint(output):
    """A fixed word for why a command failed, from its output, or None."""
    install = re.search(r'\b(INSTALL_(?:FAILED|PARSE_FAILED)_[A-Z_]+)\b', output)
    if install:
        return install[1]
    hint = next((name for name, pattern in ADB_HINTS if re.search(pattern, output)), None)
    if hint:
        return hint
    code = re.search(r'Failure \[-?(\d+)\]', output)
    if code:
        return f'failure_code_{code[1]}'
    exception = re.search(r'\b([A-Z][A-Za-z]*(?:Exception|Error))\b', output)
    return exception[1] if exception else None


def command_step(args):
    """A command's leading plain words (`install`, `shell_pm_grant`), never a path, serial,
    package or value: safe to report from CI."""
    words = [str(a) for a in args]
    name = Path(words[0]).name
    words = words[1:]
    if name == 'adb' and words[:1] == ['-s']:
        words = words[2:]
    step = [] if name == 'adb' else [name]
    for word in words:
        if len(step) == 3 or not re.fullmatch(r'[a-z][a-z0-9-]*', word):
            break
        step.append(word)
    return '_'.join(w for w in step if re.fullmatch(r'[a-z][a-z0-9-]*', w)) or 'command'


def command(args, *, env=None, timeout=10, input=None):
    result = subprocess.run([str(a) for a in args], capture_output=True, text=True,
                            timeout=timeout, env=env, input=input)
    output = result.stdout + '\n' + result.stderr
    matched = next((name for name, pattern in FAILURE_PATTERNS if re.search(pattern, output)), None)
    if result.returncode or matched:
        # Fixed words only: the step, then Android's install code, adb's reason or how it failed.
        # "_unrecognized": it printed something no hint names (adb's progress lines included).
        why = failure_hint(output) or (
            f'exit_{result.returncode}{"_unrecognized" if output.strip() else ""}' if result.returncode
            else f'matched_{matched}')
        raise InfrastructureError(f'COMMAND_FAILED_OR_UNAVAILABLE:{command_step(args)}:{why}')
    return result.stdout.strip()


def process_info(pid):
    if platform.system() == 'Linux':
        proc = Path('/proc') / str(pid)
        # Linux ps comm is a short name, not an executable path. Bind the actual
        # SDK executable and kernel birth ticks (a reused PID is not this run).
        state = (proc / 'stat').read_text().rsplit(')', 1)[1].split()
        return {'pid': pid, 'parent': int(state[1]), 'started': state[19],
                'executable': str((proc / 'exe').resolve(strict=True)),
                'argv': (proc / 'cmdline').read_bytes().decode().rstrip('\0').split('\0')}
    return {
        'pid': pid,
        'parent': int(command(['ps', '-p', str(pid), '-o', 'ppid='])),
        'started': command(['ps', '-p', str(pid), '-o', 'lstart=']),
        'executable': command(['ps', '-ww', '-p', str(pid), '-o', 'comm=']),
        'argv': shlex.split(command(['ps', '-ww', '-p', str(pid), '-o', 'command='])),
    }


def validate_process(info, expected, sdk, avd, name, port, launcher_pid):
    """Also used by offline negative tests; the live guard calls this exact check."""
    if info['pid'] != expected['pid'] or info['started'] != expected['started']:
        raise InfrastructureError('PROCESS_IDENTITY_CHANGED')
    executable = Path(info['executable']).resolve()
    qemu_root = (sdk / 'emulator/qemu').resolve()
    if not executable.is_relative_to(qemu_root) or executable.name not in QEMU_NAMES:
        raise InfrastructureError('NOT_RUN_QEMU')
    if info['pid'] != launcher_pid and info['parent'] != launcher_pid:
        raise InfrastructureError('NOT_LAUNCHER_CHILD')
    args = info['argv']
    for flag, value in (('-avd', name), ('-port', str(port)), ('-datadir', str(avd)),
                        ('-adb-path', str(Path(__file__).with_name('emulator_adb_guard.py')))):
        if args.count(flag) != 1 or args.index(flag) + 1 >= len(args) or args[args.index(flag) + 1] != value:
            raise InfrastructureError('QEMU_ARGUMENT_IDENTITY_CHANGED')


def free_port_pair():
    # Never pick the owner's conventional 5554/5555 pair, and never accept a
    # caller's arbitrary serial. Ordinary -port, not the special -ports option.
    for port in range(5570, 5590, 2):
        sockets = []
        try:
            for candidate in (port, port + 1):
                sock = socket.socket()
                sockets.append(sock)
                sock.bind(('127.0.0.1', candidate))
            return port
        except OSError:
            continue
        finally:
            for sock in sockets:
                sock.close()
    raise InfrastructureError('NO_FREE_PORT_PAIR')


class OwnedAvd:
    def __init__(self, evidence, sdk):
        # The caller just created evidence with mkdtemp. No existing manifest,
        # serial, AVD name/path or PID can be supplied to this constructor.
        self.evidence = Path(evidence).resolve()
        if (Path(evidence).is_symlink() or self.evidence.parent != approved_root() or
                not self.evidence.name.startswith('swipewise-owned-') or any(self.evidence.iterdir())):
            raise InfrastructureError('NEW_RUN_DIRECTORY_REQUIRED')
        self.sdk = Path(sdk).resolve()
        self.image, self.abi, self.flutter_platform = image_spec()
        self.root_identity = (self.evidence.stat().st_dev, self.evidence.stat().st_ino)
        self.run_id = 'q-' + uuid.uuid4().hex
        self.name = self.run_id
        self.home = self.evidence / 'avd-home'
        self.home.mkdir(mode=0o700)
        self.avd = self.home / f'{self.name}.avd'
        self.marker = self.home / 'run-owner.json'
        self.marker.write_text(json.dumps({'run_id': self.run_id, 'pid': os.getpid()}))
        self.marker_bytes = self.marker.read_bytes()
        self.home_identity = (self.home.stat().st_dev, self.home.stat().st_ino)
        self.avd_identity = None
        self.port = free_port_pair()
        self.serial = f'emulator-{self.port}'
        # W3 invokes `adb` through PATH. Pin that same client for all guarded
        # commands, rather than mixing the SDK copy with a different PATH copy.
        client = shutil.which('adb')
        if not client:
            raise InfrastructureError('ADB_CLIENT_UNAVAILABLE')
        self.adb = Path(client).resolve()
        emulator_home = self.evidence / 'emulator-home'
        emulator_home.mkdir(mode=0o700)
        self.env = dict(os.environ, ANDROID_AVD_HOME=str(self.home),
                        ANDROID_EMULATOR_HOME=str(emulator_home))
        self.process = None
        self.qemu = None
        self.transport_id = None
        self.closed = False
        self.log_handle = None
        self.log_path = None
        self.actions = []

    def files_owned(self):
        root = self.evidence.lstat()
        stat = self.home.lstat()
        if (self.evidence.is_symlink() or (root.st_dev, root.st_ino) != self.root_identity or
                self.home.is_symlink() or (stat.st_dev, stat.st_ino) != self.home_identity or
                self.marker.read_bytes() != self.marker_bytes or
                json.loads(self.marker_bytes)['run_id'] != self.run_id or
                json.loads(self.marker_bytes)['pid'] != os.getpid() or
                self.home.parent != self.evidence or self.avd.parent != self.home or
                self.avd.name != f'{self.name}.avd' or self.name != self.run_id):
            raise InfrastructureError('AVD_DIRECTORY_OWNERSHIP_CHANGED')
        if self.avd_identity:
            stat = self.avd.lstat()
            if self.avd.is_symlink() or (stat.st_dev, stat.st_ino) != self.avd_identity:
                raise InfrastructureError('AVD_PATH_CHANGED')
            ini = self.home / f'{self.name}.ini'
            if [line for line in ini.read_text().splitlines() if line.startswith('path=')] != [f'path={self.avd}']:
                raise InfrastructureError('AVD_REGISTRY_CHANGED')

    def start(self):
        self.files_owned()
        image = self.sdk / f'system-images/android-36.1/google_apis/{self.abi}'
        if not (image / 'system.img').is_file():
            raise InfrastructureError('INSTALLED_IMAGE_REQUIRED')
        if self.process and self.process.poll() is None:
            raise InfrastructureError('ALREADY_RUNNING')
        if self.avd_identity is None:
            if self.avd.exists():
                raise InfrastructureError('NEW_AVD_REQUIRED')
            manager = self.sdk / 'cmdline-tools/latest/bin/avdmanager'
            output = command([manager, 'create', 'avd', '-n', self.name, '-k', self.image, '-p', self.avd],
                             env=self.env, timeout=60, input='no\n')
            (self.evidence / 'avd-create.txt').write_text(output + '\n')
            configure_avd(self.avd / 'config.ini')
            stat = self.avd.lstat()
            self.avd_identity = (stat.st_dev, stat.st_ino)
        self.files_owned()
        # Creation may have taken seconds; refuse a port claimed in the meantime.
        with socket.socket() as console, socket.socket() as adb:
            console.bind(('127.0.0.1', self.port))
            adb.bind(('127.0.0.1', self.port + 1))
        shield = Path(__file__).with_name('emulator_adb_guard.py')
        if not shield.is_file() or not os.access(shield, os.X_OK):
            raise InfrastructureError('EMULATOR_ADB_SHIELD_UNAVAILABLE')
        self.provide_adb_key()
        args = [str(self.sdk / 'emulator/emulator'), '-avd', self.name, '-port', str(self.port),
                '-datadir', str(self.avd), '-no-window', '-no-audio', '-no-snapshot',
                # -accel on: refuse to start without KVM/HVF rather than crawl in software.
                '-no-boot-anim', '-gpu', 'swiftshader_indirect', '-no-metrics', '-accel', 'on',
                '-adb-path', str(shield)]
        self.closed = False
        self.qemu = None
        self.transport_id = None
        self.log_path = self.evidence / 'emulator.log'
        if self.log_path.exists():
            self.log_path = self.evidence / f'emulator-restart-{time.time_ns()}.log'
        self.log_handle = self.log_path.open('x')
        self.process = subprocess.Popen(args, env=self.env, stdout=self.log_handle,
                                        stderr=subprocess.STDOUT, start_new_session=True)
        self.save_owner()
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                raise InfrastructureError('EMULATOR_EXITED')
            root = process_info(self.process.pid)
            candidates = [root]
            if Path(root['executable']).name not in QEMU_NAMES:
                children = subprocess.run(['pgrep', '-P', str(self.process.pid)],
                                          capture_output=True, text=True, timeout=5)
                candidates = [process_info(int(p)) for p in children.stdout.split()]
            matches = [p for p in candidates if Path(p['executable']).name in QEMU_NAMES]
            if len(matches) == 1:
                self.qemu = matches[0]
                validate_process(self.qemu, self.qemu, self.sdk, self.avd, self.name,
                                 self.port, self.process.pid)
                self.save_owner()
                break
            time.sleep(0.2)
        if not self.qemu:
            raise InfrastructureError('RUN_QEMU_NOT_IDENTIFIED')
        self.wait_ready()
        self.save_owner()

    def provide_adb_key(self):
        """A new AVD trusts the adb key found in its emulator home at first boot; with none
        there the emulator makes its own, which the host adb never holds, and the device
        stays unauthorized (CI, 2026-12-15). Start the host server (it creates its key on a
        fresh runner) and give the emulator its public half; the private key stays put."""
        command([self.adb, 'start-server'], timeout=30)
        key = Path.home() / '.android/adbkey.pub'
        if not key.is_file():
            raise InfrastructureError('HOST_ADB_KEY_UNAVAILABLE')
        target = Path(self.env['ANDROID_EMULATOR_HOME']) / 'adbkey.pub'
        target.write_bytes(key.read_bytes())
        target.chmod(0o600)

    def host_guard(self):
        self.files_owned()
        if self.closed or not self.process or self.process.poll() is not None or not self.qemu:
            raise InfrastructureError('NO_LIVE_RUN_OWNER')
        validate_process(process_info(self.qemu['pid']), self.qemu, self.sdk, self.avd,
                         self.name, self.port, self.process.pid)
        for port in (self.port, self.port + 1):
            sockets = command(['lsof', '-nP', '-a', '-p', str(self.qemu['pid']),
                               f'-iTCP:{port}', '-sTCP:LISTEN', '-Fpn'])
            if f'p{self.qemu["pid"]}\n' not in sockets + '\n' or not re.search(rf':{port}$', sockets, re.M):
                raise InfrastructureError('PORT_PROCESS_OWNERSHIP_CHANGED')

    def raw_identity_read(self, args):
        return command([self.adb, '-s', self.serial, *args])

    def guard(self, serial=None):
        if (serial is not None and serial != self.serial) or self.serial != f'emulator-{self.port}':
            raise InfrastructureError('SERIAL_MISMATCH')
        self.host_guard()
        devices = command([self.adb, 'devices', '-l'])
        lines = [line for line in devices.splitlines() if line.split() and line.split()[0] == self.serial]
        if len(lines) != 1 or not re.match(rf'{re.escape(self.serial)}\s+device\s+', lines[0]):
            # A fixed code per adb state, never the raw line.
            state = lines[0].split()[1] if len(lines) == 1 and len(lines[0].split()) > 1 else ''
            known = state in ('offline', 'unauthorized', 'authorizing', 'connecting')
            raise InfrastructureError('TARGET_TRANSPORT_UNAVAILABLE_' + (state.upper() if known else 'MISSING'))
        match = re.search(r'\btransport_id:(\d+)\b', lines[0])
        if not match or (self.transport_id is not None and self.transport_id != match[1]):
            raise InfrastructureError('TRANSPORT_ID_CHANGED')
        self.transport_id = match[1]
        if self.raw_identity_read(['get-serialno']) != self.serial:
            raise InfrastructureError('ADB_SERIAL_IDENTITY_CHANGED')
        if self.raw_identity_read(['emu', 'avd', 'name']).splitlines() != [self.name, 'OK']:
            raise InfrastructureError('EMULATOR_AVD_IDENTITY_CHANGED')
        return {'run_id': self.run_id, 'pid': self.qemu['pid'], 'process_started': self.qemu['started'],
                'serial': self.serial, 'transport_id': self.transport_id, 'avd': str(self.avd),
                'port': self.port, 'adb_port': self.port + 1}

    def wait_ready(self):
        # A cold API 36 boot on a software GPU takes 3-7 min on CI runners (one booted
        # within 300 s, the next did not: runs 50911380690, 50951838459).
        deadline = time.monotonic() + 600
        last_error = 'BOOT_NOT_COMPLETE'
        while time.monotonic() < deadline:
            try:
                self.guard()
                # Boot completes before the package manager serves: package reads and installs
                # failed right after it (runs 50954003608, 50955677980).
                if (self.raw_identity_read(['shell', 'getprop', 'sys.boot_completed']) == '1' and
                        self.raw_identity_read(['shell', 'pm', 'path', 'android']).startswith('package:')):
                    return
            except InfrastructureError as exc:
                last_error = str(exc)  # a fixed code like TARGET_TRANSPORT_UNAVAILABLE, safe to report
            except (OSError, subprocess.SubprocessError) as exc:
                last_error = type(exc).__name__
            time.sleep(1)
        raise InfrastructureError(f'BOUNDED_BOOT_FAILURE_{last_error}')

    def run_adb(self, args, *, timeout=15):
        proof = self.guard()
        output = command([self.adb, '-s', self.serial, *args], timeout=timeout)
        self.actions.append({'at_unix_ns': time.time_ns(), 'args': [str(a) for a in args],
                             'owner': proof, 'stdout_sha256': hashlib.sha256(output.encode()).hexdigest()})
        self.save_owner()
        return output

    def send_location(self, serial, point, mode):
        # W3 remains the only coordinate/speed/formatting/timing implementation.
        import play_gpx_route
        if Path(shutil.which('adb') or '').resolve() != self.adb.resolve():
            raise InfrastructureError('PLAYER_ADB_EXECUTABLE_CHANGED')
        proof = self.guard(serial)
        play_gpx_route.send_location(serial, point, mode)
        self.actions.append({'at_unix_ns': time.time_ns(), 'input': point, 'mode': mode, 'owner': proof})
        self.save_owner()

    def save_owner(self):
        data = {'schema_version': 1, 'run_id': self.run_id, 'avd_home': str(self.home),
                'avd_path': str(self.avd), 'avd_name': self.name, 'port': self.port,
                'adb_port': self.port + 1, 'serial': self.serial, 'transport_id': self.transport_id,
                'launcher_pid': self.process.pid if self.process else None,
                'adb_client': str(self.adb),
                'qemu': self.qemu, 'home_identity': self.home_identity,
                'avd_identity': self.avd_identity, 'actions': self.actions,
                'emulator_log': str(self.log_path) if self.log_path else None,
                 'closed': self.closed, 'image': self.image, 'not_resumable': True}
        (self.evidence / 'owner.json').write_text(json.dumps(data, indent=2, sort_keys=True) + '\n')

    def close(self):
        # Do not signal by a saved PID or load a manifest. With a live process,
        # revalidate host + transport + AVD before the scoped console shutdown.
        if self.process and self.process.poll() is None:
            try:
                self.run_adb(['emu', 'kill'])
            except (InfrastructureError, subprocess.SubprocessError):
                # An offline/failed-boot transport cannot authenticate a console
                # shutdown. Host PID/birth/path/ports/nonce must still prove this
                # live run's QEMU before signalling that exact created process.
                if self.serial != f'emulator-{self.port}':
                    raise InfrastructureError('SERIAL_MISMATCH')
                self.host_guard()
                self.actions.append({'cleanup': 'SIGTERM_HOST_OWNED_QEMU', 'pid': self.qemu['pid'],
                                     'run_id': self.run_id, 'transport_id': self.transport_id})
                self.save_owner()
                os.kill(self.qemu['pid'], signal.SIGTERM)
            self.process.wait(timeout=30)
        if self.process and not self.qemu:
            raise InfrastructureError('RUN_QEMU_EXIT_NOT_CONFIRMED')
        if self.process and self.qemu['pid'] != self.process.pid:
            # A wrapper's exit, including before close(), is not proof its child stopped.
            child = subprocess.run(['ps', '-p', str(self.qemu['pid']), '-o', 'pid='],
                                   capture_output=True, text=True, timeout=5)
            if child.returncode != 1 or child.stdout.strip() or child.stderr.strip():
                raise InfrastructureError('CHILD_QEMU_EXIT_NOT_CONFIRMED')
        self.files_owned()
        self.closed = True
        self.save_owner()
        if self.log_handle:
            self.log_handle.close()
        # Retain the uniquely owned AVD files for review. No recursive deletion,
        # global provider/server reset, arbitrary PID signal or owner-AVD cleanup.


def approved_root():
    # tempfile.gettempdir() normally points to macOS's T directory, while the
    # approved task root is its pre-created opencode subdirectory.
    parent = Path(os.environ.get('TMPDIR', tempfile.gettempdir())).resolve()
    if parent.name != 'opencode':
        parent = parent / 'opencode'
    if not parent.is_dir():
        raise InfrastructureError('APPROVED_TEMP_ROOT_UNAVAILABLE')
    return parent


def new_owned_avd():
    parent = approved_root()
    evidence = Path(tempfile.mkdtemp(prefix='swipewise-owned-', dir=parent))
    return OwnedAvd(evidence, Path(os.environ['ANDROID_HOME']))
