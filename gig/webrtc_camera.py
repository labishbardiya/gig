"""Run the Pi's hardware-encoded scene stream under the camera privacy lease."""

import json
from pathlib import Path
import shlex
import subprocess
import tempfile
import time


def serve_scene(camera_code, destination):
    import sys

    binary = Path.home() / '.local/share/hey-gig/mediamtx/mediamtx'
    rtsp = 'rtsp://127.0.0.1:18554/scene'
    capture = (
        'rpicam-vid -n -t 0 --codec h264 --profile baseline --level 4.2 '
        '--mode 1536:864:10 --width 1280 --height 720 --framerate 60 '
        '--denoise cdn_off --inline --intra 30 --bitrate 2400000 --flush -o - | '
        'ffmpeg -nostdin -hide_banner -loglevel error -probesize 32768 '
        '-analyzeduration 0 -r 60 -f h264 -i pipe:0 -c:v copy '
        '-bsf:v setts=pts=N*1500:dts=N*1500:duration=1500:time_base=1/90000 '
        f'-f rtsp -rtsp_transport tcp {rtsp}'
    )
    config = {
        'rtspAddress': '127.0.0.1:18554', 'rtspTransports': ['tcp'],
        'rtmp': False, 'hls': False, 'srt': False, 'moq': False,
        'webrtcAddress': '127.0.0.1:18889', 'webrtcLocalUDPAddress': ':18189',
        'paths': {'scene': {'runOnInit': shlex.join(['sh', '-c', capture]),
                            'runOnInitRestart': True}},
    }
    with tempfile.TemporaryDirectory(prefix='gig-webrtc-') as folder:
        configuration = Path(folder) / 'mediamtx.yml'
        configuration.write_text(json.dumps(config))
        with subprocess.Popen([str(binary), str(configuration)]) as router:
            failures = 0
            try:
                while failures < 8 and router.poll() is None:
                    # The same H.264 stream provides sparse scene snapshots for the HUD and AI.
                    started = time.monotonic()
                    snapshots = subprocess.Popen([
                        sys.executable, '-c', camera_code, '--source', 'rtsp', '--device', rtsp,
                        '--name', 'scene', '--server', destination,
                    ])
                    while router.poll() is None and snapshots.poll() is None:
                        time.sleep(0.2)
                    if snapshots.poll() is None:
                        snapshots.terminate()
                        snapshots.wait(timeout=3)
                    failures = 0 if time.monotonic() - started > 5 else failures + 1
                    time.sleep(0.5)
            finally:
                if router.poll() is None:
                    router.terminate()


if __name__ == '__main__':
    import sys

    serve_scene(*sys.argv[1:])
