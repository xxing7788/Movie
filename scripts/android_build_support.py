"""Shared Android build paths and verified, offline-by-default artifact access.

No process/global proxy changes. Explicit online builds use a proxy-free urllib
opener; a failed direct request never silently switches to an inherited proxy.
"""
from pathlib import Path
import hashlib
import os
import tempfile
import time
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def build_root():
    path = Path(os.environ.get('MARCOMOVIE_BUILD_OUTPUT', ROOT/'android/build/full')).resolve()
    if path == ROOT or ROOT.is_relative_to(path) or any(
            path.is_relative_to(ROOT/p) for p in ('android/src', 'shared', 'scripts', 'tools')):
        raise ValueError('Build output must not contain or overwrite source/cache')
    cache = dependency_root()
    if cache != ROOT and (path == cache or path.is_relative_to(cache) or cache.is_relative_to(path)):
        raise ValueError('Build output must not overlap the dependency cache')
    return path


def dependency_root():
    return Path(os.environ.get('MARCOMOVIE_DEPENDENCIES_ROOT', ROOT)).resolve()


def cache_path(relative):
    return dependency_root() / relative


def requires_android_dependency(item, include_mobile):
    """Skip purely ARM64 native archives in a TV-only build; keep shared Java and mixed ABIs."""
    members = item.get('native_members', ())
    return (include_mobile or item.get('java_classes', True) is not False
            or not members or not all(name.startswith('lib/arm64-v8a/') and name.endswith('.so')
                                      for name in members))


def sha(path):
    digest = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def zip_entry(archive, name, data, compression=zipfile.ZIP_DEFLATED):
    info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
    info.create_system = 3
    info.external_attr = 0o100644 << 16
    info.compress_type = compression
    archive.writestr(info, data)


def write_apk(resources, destination, dex_directory, native):
    """Stable ordering/metadata; build clock and output directory are not inputs."""
    with zipfile.ZipFile(resources) as source:
        entries = {n: (source.read(n), source.getinfo(n).compress_type)
                   for n in source.namelist() if not n.endswith('/')}
    added = {p.name:p.read_bytes() for p in sorted(Path(dex_directory).glob('*.dex'))}
    if not added:
        raise RuntimeError('Cannot package APK without DEX')
    added.update(native)
    if entries.keys() & added.keys():
        raise RuntimeError('Resource/native/DEX APK entry collision')
    entries.update({n:(data, zipfile.ZIP_DEFLATED) for n,data in added.items()})
    with zipfile.ZipFile(destination, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for name, (data, compression) in sorted(entries.items()):
            zip_entry(archive, name, data, compression)


def fetch_verified(destination, url, expected, algorithm='sha256'):
    """Read pinned cache, or explicitly fetch DIRECT atomically with bounded IO.

    Existing mismatched artifacts fail closed, not replaced. No range/HEAD-only
    success claims. The first bounded data read is the direct-connect probe and
    the same response continues to a complete, checked download.
    """
    destination = Path(destination)
    if not destination.is_file():
        if os.environ.get('MARCOMOVIE_BUILD_ONLINE') != '1':
            raise RuntimeError('Offline artifact missing (no download attempted): ' + str(destination))
        if not url.startswith('https://'):
            raise ValueError('Build artifact requires HTTPS')
        destination.parent.mkdir(parents=True, exist_ok=True)
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        request = urllib.request.Request(url, headers={'User-Agent': 'MarcoMovie-Build/2.0'})
        temporary = None
        started = time.monotonic()
        try:
            with opener.open(request, timeout=30) as response:
                if response.status != 200 or not response.geturl().startswith('https://'):
                    raise RuntimeError('Invalid direct artifact response')
                first = response.read(64 * 1024)
                if not first:
                    raise RuntimeError('Empty direct artifact response')
                print('DOWNLOAD direct (inherited/system proxy disabled for this request): ' + destination.name)
                with tempfile.NamedTemporaryFile(dir=destination.parent, prefix=destination.name+'.', suffix='.partial', delete=False) as output:
                    temporary = Path(output.name)
                    output.write(first)
                    total = len(first)
                    for block in iter(lambda: response.read(1024 * 1024), b''):
                        total += len(block)
                        if total > 2 * 1024**3 or time.monotonic() - started > 600:
                            raise RuntimeError('Direct artifact download exceeded byte/time budget')
                        output.write(block)
            actual = hashlib.new(algorithm, temporary.read_bytes()).hexdigest()
            if actual != expected:
                raise RuntimeError('Artifact digest mismatch: ' + destination.name)
            temporary.replace(destination)
        finally:
            if temporary is not None and temporary.exists():
                temporary.unlink()
    actual = hashlib.new(algorithm, destination.read_bytes()).hexdigest()
    if actual != expected:
        raise RuntimeError('Artifact digest mismatch: ' + destination.name)
    return destination
