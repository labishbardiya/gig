"""Start a private Mac viewer and run the selected camera senders over SSH."""
import argparse
import json
import os
import re
import secrets
import shlex
import ssl
import subprocess
import sys
import threading
import time
from pathlib import Path
from http.server import ThreadingHTTPServer

from gig.server import library_path, make_server
from gig.voice import PiVoice


# Executed with the Pi's system Python so apt-installed camera libraries are visible.
# Keep stdin open as a session lease. SSH disconnection closes it on the Pi.
REMOTE = """
import json, os, select, signal, subprocess, sys, urllib.request

payload = json.loads(sys.stdin.buffer.readline())
env = dict(os.environ, GIG_TOKEN=payload['token'], PYTHONUNBUFFERED='1')
children = []
last_oled = None
native_child = None
native_failed = False
oled_available = os.access("/dev/i2c-1", os.R_OK | os.W_OK)

def stop_capture():
    for child in children:
        try:
            os.killpg(child.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
    for child in children:
        try:
            child.wait(timeout=2)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(child.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            child.wait()
    children.clear()

try:
    while True:
        if select.select([sys.stdin], [], [], 0.5)[0] and not os.read(0, 1):
            break
        paused = False
        cue = None
        if payload.get('privacy_url'):
            request = urllib.request.Request(payload['privacy_url'],
                headers={'Authorization': 'Bearer ' + payload['token']})
            try:
                with urllib.request.urlopen(request, timeout=1) as response:
                    state = json.load(response)
                    paused = state.get('camera_paused', state['paused'])
                    cue = state.get('oled')
            except (OSError, ValueError, KeyError):
                paused = True
        if oled_available:
            cue = cue or ["GIG READY", ""]
            if cue != last_oled:
                result = subprocess.run([sys.executable, "-c", payload["oled_code"], json.dumps(cue)],
                                        stdin=subprocess.DEVNULL, check=False)
                last_oled = cue
                if result.returncode:
                    oled_available = False
        if paused:
            stop_capture()
            continue
        if not children:
            if payload.get('native_code') and not native_failed:
                native_child = subprocess.Popen(
                    [sys.executable, '-c', payload['native_code'], payload['code'], payload['destination']],
                    stdin=subprocess.DEVNULL, env=env, start_new_session=True)
                children.append(native_child)
            for args in payload['senders']:
                if args[1] == 'csi' and native_child in children:
                    continue
                children.append(subprocess.Popen(
                    [sys.executable, '-c', payload['code'], *args],
                    stdin=subprocess.DEVNULL, env=env, start_new_session=True))
        for child in children:
            if child.poll() is not None:
                if child is native_child:
                    native_failed = True
                    stop_capture()
                    break
                raise SystemExit(child.returncode or 1)
finally:
    stop_capture()
"""


def run_sender(command, packet):
    with subprocess.Popen(command, stdin=subprocess.PIPE, text=True) as link:
        try:
            link.stdin.write(packet)
            link.stdin.flush()
            return link.wait()
        except BrokenPipeError:
            return link.wait()
        finally:
            try:
                link.stdin.close()
            except BrokenPipeError:
                pass
            if link.poll() is None:
                try:
                    link.wait(timeout=4)
                except subprocess.TimeoutExpired:
                    link.terminate()
                    try:
                        link.wait(timeout=2)
                    except subprocess.TimeoutExpired:
                        link.kill()


def supervise_sender(command, packet, *, reconnect):
    delay = 1
    try:
        while True:
            started = time.monotonic()
            status = run_sender(command, packet)
            if not reconnect:
                return status
            if time.monotonic() - started >= 30:
                delay = 1
            print(f'Pi camera connection ended (status {status}). Retrying in {delay}s.', flush=True)
            time.sleep(delay)
            delay = min(30, delay * 2)
    except KeyboardInterrupt:
        return 130


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('pi', help='Pi SSH destination, for example gig@gig-pi.local')
    parser.add_argument('--native-scene', action='store_true', help='Serve an optional 720p60 WebRTC scene feed')
    parser.add_argument('--scene-fps', type=int, choices=range(1, 61), default=5, metavar='1–60')
    parser.add_argument('--camera', choices=['usb', 'csi', 'both'], default='usb')
    parser.add_argument('--device', default='/dev/video0', help='USB video capture device on the Pi')
    parser.add_argument('--identity-file', help='SSH private key path')
    parser.add_argument('--port', type=int, default=0, help='Mac viewer port (18765 for the USB tablet companion)')
    parser.add_argument('--remote-port', type=int, default=18880)
    parser.add_argument('--token-file', type=Path, help='Read a session token from a private file')
    parser.add_argument('--tablet-ip', help='Optional local interface for the tablet HTTPS listener')
    parser.add_argument('--tablet-port', type=int, default=18766)
    parser.add_argument('--tablet-cert', type=Path)
    parser.add_argument('--tablet-key', type=Path)
    args = parser.parse_args()
    if args.native_scene and args.camera == 'usb':
        parser.error('--native-scene requires --camera csi or both')
    native_port = 18892 if args.native_scene else None
    tablet_config = (args.tablet_ip, args.tablet_cert, args.tablet_key)
    if any(tablet_config) and not all(tablet_config):
        parser.error('Supply --tablet-ip, --tablet-cert, and --tablet-key together.')
    if not 1 <= args.tablet_port <= 65535:
        parser.error('The tablet port must be between 1 and 65535.')
    if not re.fullmatch(r'[A-Za-z0-9_][A-Za-z0-9_.@-]*', args.pi):
        parser.error('Supply an SSH hostname or user@hostname')
    if not 1 <= args.remote_port <= 65535:
        parser.error('The remote port must be between 1 and 65535')

    if not 0 <= args.port <= 65535:
        parser.error('Viewer port must be between 0 and 65535')
    if args.token_file:
        try:
            token = args.token_file.read_text().strip()
        except OSError:
            parser.error('Could not read the session token file.')
    else:
        token = os.environ.get('GIG_TOKEN') or secrets.token_urlsafe(32)
    if len(token) < 24:
        parser.error("GIG_TOKEN must be at least 24 characters")
    voice = PiVoice(args.pi, args.identity_file, args.remote_port, token) if args.identity_file else None
    viewer = make_server('127.0.0.1', args.port, token, library_path(), voice, enable_telegram=True, native_scene_port=native_port)
    tablet = None
    tablet_worker = None
    if args.tablet_ip:
        try:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.minimum_version = ssl.TLSVersion.TLSv1_2
            context.load_cert_chain(args.tablet_cert, args.tablet_key)
            class TabletServer(ThreadingHTTPServer):
                def get_request(self):
                    connection, address = super().get_request()
                    connection.settimeout(15)
                    return connection, address

            tablet = TabletServer((args.tablet_ip, args.tablet_port), viewer.RequestHandlerClass)
            tablet.socket = context.wrap_socket(tablet.socket, server_side=True, do_handshake_on_connect=False)
            tablet_worker = threading.Thread(target=tablet.serve_forever, daemon=True)
            tablet_worker.start()
        except (OSError, ValueError) as error:
            if tablet:
                tablet.server_close()
            print(f'Tablet HTTPS unavailable: {error}', file=sys.stderr, flush=True)
            tablet = None
    worker = threading.Thread(target=viewer.serve_forever, daemon=True)
    worker.start()
    destination = f'http://127.0.0.1:{args.remote_port}'
    senders = []
    if args.camera in ('usb', 'both'):
        senders.append(['--source', 'usb', '--device', args.device, '--name', 'reading', '--server', destination])
    if args.camera in ('csi', 'both'):
        senders.append(['--source', 'csi', '--name', 'scene', '--server', destination, '--fps', str(args.scene_fps)])
    code = Path(__file__).with_name('camera.py').read_text()
    packet = json.dumps({'token': token, 'senders': senders, 'code': code, 'oled_code': Path(__file__).with_name('oled.py').read_text(),
                         'privacy_url': destination + '/privacy', 'destination': destination,
                         'native_code': Path(__file__).with_name('webrtc_camera.py').read_text() if native_port else None}) + '\n'
    forward = f'127.0.0.1:{args.remote_port}:127.0.0.1:{viewer.server_port}'
    command = ['ssh', '-T', '-o', 'ExitOnForwardFailure=yes', '-o', 'ConnectTimeout=8',
               '-o', 'ServerAliveInterval=5', '-o', 'ServerAliveCountMax=2',
               '-R', forward]
    if native_port:
        command.extend(['-L', f'127.0.0.1:{native_port}:127.0.0.1:18889'])
    if args.identity_file:
        command.extend(['-i', args.identity_file, '-o', 'IdentitiesOnly=yes', '-o', 'BatchMode=yes'])
    command.extend([args.pi, shlex.join(['/usr/bin/python3', '-c', REMOTE])])
    print(f'On this computer open http://127.0.0.1:{viewer.server_port}', flush=True)
    if not args.token_file and not os.environ.get('GIG_TOKEN'):
        print(f'Paste this session token into the viewer: {token}', flush=True)
    print('Keep this terminal open. Press Ctrl+C here to stop capture.', flush=True)
    try:
        return supervise_sender(command, packet, reconnect=bool(args.identity_file))
    finally:
        if tablet:
            tablet.shutdown()
            tablet.server_close()
            tablet_worker.join()
        viewer.shutdown()
        viewer.server_close()
        worker.join()


if __name__ == '__main__':
    sys.exit(main())
