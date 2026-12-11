# MWYD warm yt-dlp server.
# Python and yt-dlp are loaded once and kept in memory. For every download the app connects to the
# unix socket, passes the write ends of its output pipes plus the yt-dlp arguments, and this process
# forks: the child starts running yt-dlp at once, with no interpreter start-up and no imports left to do.
import json
import os
import signal
import socket
import sys

entry, sock_path, ffmpeg_path = sys.argv[1], sys.argv[2], (sys.argv[3] if len(sys.argv) > 3 else '')
sys.path.insert(0, entry)
parent_pid = os.getppid()

import yt_dlp  # noqa: E402
from yt_dlp import YoutubeDL  # noqa: E402,F401

for name in (
    'yt_dlp.extractor.youtube', 'yt_dlp.extractor.generic',
    'yt_dlp.networking._requests', 'yt_dlp.networking._urllib', 'yt_dlp.networking._websockets',
    'yt_dlp.networking._curlcffi', 'yt_dlp.downloader.http', 'yt_dlp.downloader.fragment',
    'yt_dlp.downloader.dash', 'yt_dlp.downloader.hls', 'yt_dlp.downloader.external',
    'yt_dlp.postprocessor.ffmpeg', 'yt_dlp.postprocessor.embedthumbnail',
    'yt_dlp.postprocessor.sponsorblock', 'yt_dlp.postprocessor.modify_chapters',
    'yt_dlp.postprocessor.metadataparser', 'mutagen', 'certifi', 'ssl', 'sqlite3',
):
    try:
        __import__(name)
    except Exception:
        pass

if ffmpeg_path:
    # yt-dlp asks ffmpeg and ffprobe for their versions on every run; ask once here and keep the answer
    try:
        from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor
        token = FFmpegPostProcessor._ffmpeg_location.set(ffmpeg_path)
        try:
            pp = FFmpegPostProcessor()
            pp._get_ffmpeg_version('ffmpeg')
            pp._get_ffmpeg_version('ffprobe')
        finally:
            FFmpegPostProcessor._ffmpeg_location.reset(token)
    except Exception:
        pass

signal.signal(signal.SIGCHLD, signal.SIG_IGN)  # finished jobs are reaped by the kernel

try:
    os.unlink(sock_path)
except FileNotFoundError:
    pass
server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
server.bind(sock_path)
server.listen(16)
server.settimeout(3)
print('READY', flush=True)


def run_job(conn, request, fds):
    signal.signal(signal.SIGCHLD, signal.SIG_DFL)  # yt-dlp waits on ffmpeg, so it needs normal child status
    sys.argv[0] = 'yt-dlp'
    os.setsid()  # own process group, so cancelling also stops ffmpeg
    code = 1
    try:
        conn.sendall(f'PID {os.getpid()}\n'.encode())
        null = os.open(os.devnull, os.O_RDONLY)
        os.dup2(null, 0)
        os.dup2(fds[0], 1)
        os.dup2(fds[1] if len(fds) > 1 else fds[0], 2)
        for fd in set(fds + [null]):
            if fd > 2:
                os.close(fd)
        try:
            yt_dlp.main(request['args'])
            code = 0
        except SystemExit as e:
            if e.code is None:
                code = 0
            elif isinstance(e.code, int):
                code = e.code
            else:
                sys.stderr.write(f'{e.code}\n')
                code = 1
        except BaseException:
            import traceback
            traceback.print_exc()
            code = 1
    finally:
        try:
            sys.stdout.flush()
            sys.stderr.flush()
        except Exception:
            pass
        for fd in (1, 2):
            try:
                os.close(fd)
            except OSError:
                pass
        try:
            conn.sendall(f'EXIT {code}\n'.encode())
        except Exception:
            pass
        os._exit(code if 0 <= code < 256 else 1)


while True:
    try:
        conn, _ = server.accept()
    except socket.timeout:
        if os.getppid() != parent_pid:
            sys.exit(0)  # the app is gone
        continue
    except OSError:
        continue
    fds = []
    try:
        conn.settimeout(10)
        data, fds, _, _ = socket.recv_fds(conn, 1 << 16, 4)
        while not data.endswith(b'\n'):
            more = conn.recv(1 << 16)
            if not more:
                raise EOFError
            data += more
        request = json.loads(data.decode('utf-8'))
        conn.settimeout(None)
        if not fds:
            raise ValueError('no output pipes')
    except Exception:
        for fd in fds:
            try:
                os.close(fd)
            except OSError:
                pass
        conn.close()
        continue
    pid = os.fork()
    if pid == 0:
        server.close()
        run_job(conn, request, list(fds))
    for fd in fds:
        try:
            os.close(fd)
        except OSError:
            pass
    conn.close()
