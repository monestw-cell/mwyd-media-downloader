# MWYD warm yt-dlp server.
# Python and yt-dlp are loaded once and kept in memory. For every download the app connects to the
# unix socket, passes the write ends of its output pipes plus the yt-dlp arguments, and this process
# forks: the child starts running yt-dlp at once, with no interpreter start-up and no imports left to do.
#
# The children also download faster than a plain yt-dlp run (see "Download speed" below): YouTube
# video and audio are fetched at the same time, each split into byte ranges fetched in parallel, and
# the SponsorBlock lookup and the thumbnail no longer hold up the start of the transfer.
import gc
import json
import math
import os
import signal
import socket
import sys
import threading
import urllib.parse

# Also runs a single download without the server ("--once"), when the server isn't ready: that run then
# gets the same faster download and finishing as a fork of the server.
#   server:  mwyd_warm.py <yt-dlp entry> <socket> [ffmpeg]
#   once:    mwyd_warm.py <yt-dlp entry> --once [--mwyd-no-split] <yt-dlp arguments...>
ONCE = len(sys.argv) > 2 and sys.argv[2] == '--once'
entry, sock_path = sys.argv[1], sys.argv[2]
ffmpeg_path = '' if ONCE else (sys.argv[3] if len(sys.argv) > 3 else '')
sys.path.insert(0, entry)
parent_pid = os.getppid()

# The app may start this from a low-priority background thread, and Linux hands that priority on to
# us and to every download we fork. Downloads are what the user is waiting for: run at normal priority.
try:
    os.setpriority(os.PRIO_PROCESS, 0, 0)
except Exception:
    pass

import yt_dlp  # noqa: E402
from yt_dlp import YoutubeDL  # noqa: E402

# Loading ahead only pays off in the server, where every fork reuses it.
if not ONCE:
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

    # Do the parts of a download that don't touch the network once, here: reading the options, building
    # the list of sites, setting up the post-processors. Every fork then finds that work done (patterns
    # compiled, classes loaded) instead of redoing it.
    try:
        from yt_dlp.extractor import gen_extractor_classes
        list(gen_extractor_classes())
        warm_args = [
            '--ignore-config', '--newline', '--no-warnings', '-N', '3', '--continue', '--no-mtime',
            '--no-cache-dir', '--sponsorblock-mark', 'all', '--embed-chapters', '--merge-output-format', 'mp4',
            '--convert-thumbnails', 'jpg', '-S', 'res:720', '-f', 'bv*[height<=720]+ba/b',
            '--embed-subs', '--sub-format', 'srt/best', '--sub-langs', 'ar,en',
            '-o', '%(uploader).30B - %(title).170B.%(ext)s',
            '--replace-in-metadata', 'title', '^.*$', 'x', '--parse-metadata', '%(title)s:%(meta_title)s',
            '--parse-metadata', '%(uploader)s:%(artist)s', '--embed-metadata', '--embed-thumbnail',
            '-x', '--audio-format', 'mp3', '--keep-video',
        ]
        if ffmpeg_path:
            warm_args += ['--ffmpeg-location', ffmpeg_path]
        with YoutubeDL(yt_dlp.parse_options(warm_args).ydl_opts):
            pass
    except BaseException:
        pass


# ---------------------------------------------------------------------------------------------
# Download speed. These change how a forked download runs; none of it runs in this process.
# ---------------------------------------------------------------------------------------------
from yt_dlp.postprocessor.ffmpeg import FFmpegThumbnailsConvertorPP  # noqa: E402
from yt_dlp.postprocessor.sponsorblock import SponsorBlockPP  # noqa: E402
from yt_dlp.utils import update_url_query  # noqa: E402

SPLIT_HOSTS = tuple(h for h in os.environ.get('MWYD_SPLIT_HOSTS', 'googlevideo.com').split(',') if h)
SPLIT_PARTS = 16                   # aim for this many ranges per file
SPLIT_MIN_CHUNK = 1 << 20          # but no range smaller than 1 MiB
SPLIT_MAX_CHUNK = 8 << 20          # or bigger than 8 MiB
SPLIT_CONNECTIONS = 10             # at least this many ranges in flight, shared by video and audio


# Files the app downloads itself. On a phone the app can start the transfer from the links the download
# sheet already has before this program is even ready; such a format comes with protocol "mwyd_local"
# and the path the app writes it to. yt-dlp waits here until the app has the whole file ("<path>.done")
# and takes it by renaming it; the merge and the rest go on as usual. "<path>.failed" means the app
# couldn't download it, and this run ends with an error so that the app tries the usual way.
import shutil  # noqa: E402
import time  # noqa: E402

from yt_dlp import downloader as _downloader  # noqa: E402
from yt_dlp.downloader.common import FileDownloader  # noqa: E402
from yt_dlp.utils import DownloadError  # noqa: E402


class MwydLocalFD(FileDownloader):
    def real_download(self, filename, info_dict):
        src = info_dict.get('mwyd_local')
        if not src:
            raise DownloadError('no file from the app for this format')
        done, failed = src + '.done', src + '.failed'
        self.to_screen(f'[download] Destination: {filename}')
        while not os.path.exists(done):
            if os.path.exists(failed):
                raise DownloadError('the app could not download this file itself')
            time.sleep(0.1)
        os.makedirs(os.path.dirname(os.path.abspath(filename)) or '.', exist_ok=True)
        try:
            os.replace(src, filename)
        except OSError:
            shutil.move(src, filename)
        for marker in (done, failed):
            try:
                os.remove(marker)
            except OSError:
                pass
        self._hook_progress({
            'filename': filename,
            'status': 'finished',
            'total_bytes': os.path.getsize(filename),
            'downloaded_bytes': os.path.getsize(filename),
        }, info_dict)
        return True


_downloader.PROTOCOL_MAP['mwyd_local'] = MwydLocalFD


def _filesize(fmt):
    size = fmt.get('filesize')
    if not size:
        try:
            size = int(urllib.parse.parse_qs(urllib.parse.urlparse(fmt['url']).query)['clen'][0])
        except Exception:
            size = None
    return size if isinstance(size, int) and size > 0 else None


def _splittable(fmt):
    if fmt.get('protocol') not in ('https', 'http') or not fmt.get('url') or fmt.get('is_live'):
        return False
    host = urllib.parse.urlparse(fmt['url']).hostname or ''
    return any(host == h or host.endswith('.' + h) for h in SPLIT_HOSTS) and _filesize(fmt) is not None


def _split(fmt):
    size = _filesize(fmt)
    chunk = min(max(math.ceil(size / SPLIT_PARTS), SPLIT_MIN_CHUNK), SPLIT_MAX_CHUNK)
    fmt['protocol'] = 'http_dash_segments_generator'
    fmt['fragments'] = [
        {'url': update_url_query(fmt['url'], {'range': f'{start}-{min(start + chunk, size) - 1}'})}
        for start in range(0, size, chunk)]
    fmt.pop('downloader_options', None)


def split_into_ranges(ydl, info):
    """YouTube serves each file slowly over one connection, and yt-dlp fetches video and audio one
    after the other. Describe each file as a list of byte ranges instead: yt-dlp then fetches several
    ranges at once and, for a video and an audio file, both files at the same time."""
    params = ydl.params
    ranges = params.get('download_ranges')
    if (os.environ.get('MWYD_NO_SPLIT') == '1' or params.get('external_downloader') or params.get('test')
            or getattr(ranges, 'chapters', None) or getattr(ranges, 'ranges', None)
            or getattr(ranges, 'from_info', False) or (ranges is not None and not hasattr(ranges, 'ranges'))
            or info.get('section_start') is not None or info.get('section_end') is not None
            or info.get('is_live') or params.get('skip_download') or params.get('simulate')):
        return
    formats = info.get('requested_formats') or [info]
    if not all(_splittable(f) for f in formats):
        return
    for f in formats:
        _split(f)
    info['protocol'] = '+'.join(f['protocol'] for f in formats)
    params['concurrent_fragment_downloads'] = max(
        params.get('concurrent_fragment_downloads') or 1, SPLIT_CONNECTIONS)
    # a missing range would leave a hole in the file, so every range has to arrive
    params['skip_unavailable_fragments'] = False


class _Background:
    def __init__(self, func, *args):
        self.result, self.error = None, None
        self._thread = threading.Thread(target=self._run, args=(func, *args), daemon=True)
        self._thread.start()

    def _run(self, func, *args):
        try:
            self.result = func(*args)
        except BaseException as e:
            self.error = e

    def get(self):
        self._thread.join()
        if self.error is not None:
            raise self.error
        return self.result


# SponsorBlock and the thumbnail conversion normally run before the transfer starts. They only matter
# for the finished file, so they run with the other post-processors after the download.
_orig_add_pp = YoutubeDL.add_post_processor


def _add_post_processor(self, pp, when='post_process'):
    if isinstance(pp, SponsorBlockPP) and when in ('pre_process', 'after_filter', 'video', 'before_dl'):
        when = 'post_process'
    elif (isinstance(pp, FFmpegThumbnailsConvertorPP) and when == 'before_dl'
          and not self.params.get('skip_download')):
        when = 'post_process'
    return _orig_add_pp(self, pp, when)


YoutubeDL.add_post_processor = _add_post_processor

# The SponsorBlock lookup starts as soon as the video is known, alongside the download.
_orig_get_segments = SponsorBlockPP._get_sponsor_segments


def _get_sponsor_segments(self, video_id, service):
    job = getattr(self, '_mwyd_prefetch', {}).pop((video_id, service), None)
    if job is not None:
        try:
            return job.get()
        except Exception:
            pass  # ask again the normal way, which reports any error properly
    return _orig_get_segments(self, video_id, service)


SponsorBlockPP._get_sponsor_segments = _get_sponsor_segments

# The thumbnail is fetched alongside the download, and waited for just before post-processing.
_orig_write_thumbnails = YoutubeDL._write_thumbnails


def _write_thumbnails(self, label, info_dict, filename, thumb_filename_base=None):
    if (label != 'video' or self.params.get('skip_download') or self.params.get('simulate')
            or not (self.params.get('writethumbnail') or self.params.get('write_all_thumbnails'))
            or getattr(self, '_mwyd_thumbs', None) is not None):
        return _orig_write_thumbnails(self, label, info_dict, filename, thumb_filename_base)
    # a shallow copy keeps the extension as it is now; the thumbnail entries themselves are shared,
    # so the file paths written into them reach the post-processors
    self._mwyd_thumbs = _Background(
        _orig_write_thumbnails, self, label, dict(info_dict), filename, thumb_filename_base)
    return []


YoutubeDL._write_thumbnails = _write_thumbnails

_orig_post_process = YoutubeDL.post_process


def _post_process(self, filename, info, files_to_move=None):
    job = getattr(self, '_mwyd_thumbs', None)
    if job is not None:
        self._mwyd_thumbs = None
        try:
            written = job.get()
        except Exception as e:
            self.report_warning(f'Unable to download thumbnail: {e}')
            written = None
        if written:
            if files_to_move is None:
                files_to_move = {}
            files_to_move.update(dict(written))
    return _orig_post_process(self, filename, info, files_to_move)


YoutubeDL.post_process = _post_process

_orig_process_info = YoutubeDL.process_info


def _process_info(self, info_dict):
    self._mwyd_thumbs = None
    try:
        for pp in self._pps.get('post_process', []):
            if isinstance(pp, SponsorBlockPP) and info_dict.get('extractor_key') in pp.EXTRACTORS:
                key = (info_dict['id'], pp.EXTRACTORS[info_dict['extractor_key']])
                if not hasattr(pp, '_mwyd_prefetch'):
                    pp._mwyd_prefetch = {}
                pp._mwyd_prefetch[key] = _Background(_orig_get_segments, pp, *key)
    except Exception:
        pass
    try:
        split_into_ranges(self, info_dict)
    except Exception:
        pass
    return _orig_process_info(self, info_dict)


YoutubeDL.process_info = _process_info

# Finishing large files. yt-dlp asks ffmpeg for "+faststart" on every file it writes, so the merge and
# the metadata pass each write the whole file twice, and adding the cover afterwards (mutagen) then has
# to shift all of the video data once more. On a phone the file is played from local storage, where the
# index at the end is fine, so leave it there: each pass writes the file once and the cover goes in
# without moving the video.
import yt_dlp.postprocessor.ffmpeg as _ffmpeg_pp  # noqa: E402

_OrigPopen = _ffmpeg_pp.Popen


class _NoFaststartPopen(_OrigPopen):
    @classmethod
    def run(cls, args, *a, **kw):
        try:
            if os.environ.get('MWYD_KEEP_FASTSTART') != '1' and 'ffmpeg' in os.path.basename(str(args[0])):
                args = list(args)
                i = 0
                while i < len(args) - 1:
                    if str(args[i]) == '-movflags' and str(args[i + 1]) == '+faststart':
                        del args[i:i + 2]
                    else:
                        i += 1
        except Exception:
            pass
        return super().run(args, *a, **kw)


_ffmpeg_pp.Popen = _NoFaststartPopen

# The finished video in one write. Normally the merge writes the whole file, then adding the title and
# chapters writes it all again, then the app copies it out of its cache into the download folder: three
# full writes, which for a 4K video take longer than the download. Instead:
#  - SponsorBlock and the chapter marks are worked out before the merge (the segments were fetched
#    during the download), and the title, metadata and chapters go into the merge itself, so the
#    separate metadata pass has nothing left to do;
#  - when the app asks for the result in another folder (-P home: with -P temp:), the merge writes it
#    there directly, so the move at the end is a rename on the same storage.
# Anything unusual (cuts requested, a format other than mp4, an error) falls back to yt-dlp's own way.
# --- finishing patches start
import copy as _copy  # noqa: E402

from yt_dlp.postprocessor.common import PostProcessor as _PP  # noqa: E402
from yt_dlp.postprocessor.ffmpeg import FFmpegMergerPP, FFmpegMetadataPP  # noqa: E402
from yt_dlp.postprocessor.modify_chapters import ModifyChaptersPP  # noqa: E402
from yt_dlp.utils import prepend_extension as _prepend_ext, replace_extension as _replace_ext  # noqa: E402

_orig_merger_run = FFmpegMergerPP.run
_orig_metadata_run = FFmpegMetadataPP.run
_orig_modify_chapters_run = ModifyChaptersPP.run
_orig_sponsorblock_run = SponsorBlockPP.run


def _pp_of(ydl, cls):
    for pp in (getattr(ydl, '_pps', {}).get('post_process') or []):
        if isinstance(pp, cls):
            return pp
    return None


def _cuts_requested(mc):
    return bool(mc._remove_sponsor_segments or mc._remove_chapters_patterns or mc._ranges_to_remove)


def _metadata_key(meta, info):
    chapters = [(c.get('start_time'), c.get('end_time'), c.get('title')) for c in info.get('chapters') or []]
    opts = [a for o in meta._get_metadata_opts(info) for a in o] if meta._add_metadata else []
    return repr((chapters if meta._add_chapters else [], opts))


def _fold_plan(merger, info):
    """Works out now what SponsorBlock, the chapter marks and the metadata pass would do after the
    merge. Returns (chapters file or None, metadata options, key) or None to merge the usual way."""
    ydl = merger._downloader
    meta = _pp_of(ydl, FFmpegMetadataPP)
    if meta is None or info.get('ext') not in ('mp4', 'm4v', 'mov'):
        return None
    mc = _pp_of(ydl, ModifyChaptersPP)
    if mc is not None and _cuts_requested(mc):
        return None
    sb = _pp_of(ydl, SponsorBlockPP)
    video_part = next((f.get('filepath') for f in info.get('requested_formats') or []
                       if f.get('vcodec') != 'none' and f.get('filepath')), None)
    if not video_part or not os.path.exists(video_part):
        return None
    # work on a copy, so that if anything fails here the usual post-processors start from scratch
    work = dict(info)
    work['chapters'] = _copy.deepcopy(info.get('chapters'))
    work['filepath'] = video_part  # these only read the duration from it
    if sb is not None:
        _orig_sponsorblock_run(sb, work)
    if mc is not None:
        _orig_modify_chapters_run(mc, work)
    meta._fixup_chapters(work)
    chapters_file = None
    if meta._add_chapters and work.get('chapters'):
        chapters_file = _replace_ext(info['filepath'], 'meta')
        list(FFmpegMetadataPP._get_chapter_opts(work['chapters'], chapters_file))
    opts = [a for o in meta._get_metadata_opts(work) for a in o] if meta._add_metadata else []
    if chapters_file is None and not opts:
        return None
    for key in ('chapters', 'sponsorblock_chapters'):
        if key in work:
            info[key] = work[key]
    return chapters_file, opts, _metadata_key(meta, info)


@_PP._restrict_to(images=False)
def _merger_run(self, info):
    filename = info['filepath']
    target = filename
    final_dir = info.get('__finaldir')
    if final_dir and os.path.abspath(final_dir) != os.path.dirname(os.path.abspath(filename)):
        try:
            os.makedirs(final_dir, exist_ok=True)
            if os.access(final_dir, os.W_OK):
                target = os.path.join(final_dir, os.path.basename(filename))
        except OSError:
            target = filename
    try:
        plan = _fold_plan(self, info)
    except Exception as e:
        self.write_debug(f'Adding the title and chapters after the merge instead: {e}')
        plan = None
    if plan is None and target == filename:
        return _orig_merger_run(self, info)

    chapters_file, meta_opts, key = plan or (None, [], None)
    inputs = list(info['__files_to_merge'])
    args = ['-c', 'copy']
    audio_streams = 0
    for (i, fmt) in enumerate(info['requested_formats']):
        if fmt.get('acodec') != 'none':
            args.extend(['-map', f'{i}:a:0'])
            aac_fixup = fmt['protocol'].startswith('m3u8') and self.get_audio_codec(fmt['filepath']) == 'aac'
            if aac_fixup:
                args.extend([f'-bsf:a:{audio_streams}', 'aac_adtstoasc'])
            audio_streams += 1
        if fmt.get('vcodec') != 'none':
            args.extend(['-map', f'{i}:v:0'])
    if chapters_file:
        args.extend(['-map_metadata', str(len(inputs)), '-map_chapters', str(len(inputs))])
        inputs.append(chapters_file)
    args.extend(meta_opts)

    temp_filename = _prepend_ext(target, 'temp')
    self.to_screen(f'Merging formats into "{target}"' + (' with the title and chapters' if plan else ''))
    try:
        self.run_ffmpeg_multiple_files(inputs, temp_filename, args)
        os.replace(temp_filename, target)
    except BaseException:
        try:
            os.remove(temp_filename)
        except OSError:
            pass
        raise
    finally:
        if chapters_file:
            try:
                os.remove(chapters_file)
            except OSError:
                pass
    info['filepath'] = target
    if plan:
        info['__mwyd_folded'] = key
    return info['__files_to_merge'], info


FFmpegMergerPP.run = _merger_run


def _sponsorblock_run(self, info):
    if info.get('__mwyd_folded') is not None:
        return [], info  # already done before the merge
    return _orig_sponsorblock_run(self, info)


def _modify_chapters_run(self, info):
    if info.get('__mwyd_folded') is not None and not _cuts_requested(self):
        return [], info
    return _orig_modify_chapters_run(self, info)


def _metadata_run(self, info):
    folded = info.get('__mwyd_folded')
    if folded is not None:
        try:
            same = folded == _metadata_key(self, info)
        except Exception:
            same = False
        if same:
            self.to_screen('The title and chapters were added while merging')
            return [], info
    return _orig_metadata_run(self, info)


SponsorBlockPP.run = _sponsorblock_run
ModifyChaptersPP.run = _modify_chapters_run
FFmpegMetadataPP.run = _metadata_run
# --- finishing patches end


# ---------------------------------------------------------------------------------------------
# One download, no server.
# ---------------------------------------------------------------------------------------------
NO_SPLIT_FLAG = '--mwyd-no-split'

if ONCE:
    sys.argv[0] = 'yt-dlp'
    once_args = sys.argv[3:]
    if once_args and once_args[0] == NO_SPLIT_FLAG:
        os.environ['MWYD_NO_SPLIT'] = '1'
        once_args = once_args[1:]
    yt_dlp.main(once_args)
    sys.exit(0)


# ---------------------------------------------------------------------------------------------
# The server.
# ---------------------------------------------------------------------------------------------
signal.signal(signal.SIGCHLD, signal.SIG_IGN)  # finished jobs are reaped by the kernel

try:
    os.unlink(sock_path)
except FileNotFoundError:
    pass
server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
server.bind(sock_path)
server.listen(16)
server.settimeout(3)

# what is loaded now stays as it is; keep the garbage collector from walking (and so copying) those
# pages in every fork
gc.collect()
gc.freeze()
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
        if request.get('nosplit'):
            os.environ['MWYD_NO_SPLIT'] = '1'  # this fork only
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
