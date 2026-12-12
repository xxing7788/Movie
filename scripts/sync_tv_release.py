"""Validate a published TV Release before updating the two TV pointers. No signing keys."""
from pathlib import Path
import argparse
import hashlib
import io
import json
import os
import re
import subprocess
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zipfile

from prepare_github_release import REPOSITORY, feed
from sync_movie_mirror import apk_identity
from tv_update import EXPECTED_SIGNER, PACKAGE

ROOT = Path(__file__).resolve().parents[1]
API = 'https://api.github.com/repos/' + REPOSITORY
NAMES = ('android-tv.json', 'android-tv-preview.json')
LIMIT = 128 * 1024 * 1024


def require(condition, error):
    if not condition:
        raise ValueError(error)


class AssetRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        u = urllib.parse.urlsplit(newurl)
        require(u.scheme == 'https' and u.netloc in (
            'release-assets.githubusercontent.com', 'objects.githubusercontent.com'),
            'Unexpected release redirect')
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def direct(url, limit, part=None, accept='application/vnd.github+json'):
    # No tokens, ambient proxy or third-party mirrors. Never log signed redirects.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), AssetRedirect())
    headers = {'Accept': accept, 'Accept-Encoding': 'identity', 'User-Agent': 'Movie-TV-release-check'}
    if part:
        start, end, size = part
        headers['Range'] = 'bytes=%d-%d' % (start, end)
    try:
        with opener.open(urllib.request.Request(url, headers=headers), timeout=35) as response:
            if part and response.status == 206:
                require(response.headers.get('Content-Range') == f'bytes {start}-{end}/{size}',
                        'Invalid download range')
                data = response.read(end - start + 2)
                require(len(data) == end - start + 1, 'Incomplete range')
                return data
            require(response.status == 200 and (not part or start == 0), 'Unexpected HTTP status')
            data = response.read(limit + 1)
            require(len(data) <= limit, 'Oversize response')
            return data
    except urllib.error.HTTPError as error:
        raise RuntimeError(f'GitHub HTTP {error.code}') from None


def download(asset, tag, filename, limit):
    url = f'https://github.com/{REPOSITORY}/releases/download/{tag}/{filename}'
    size = asset['size']
    require(asset['state'] == 'uploaded' and asset['browser_download_url'] == url
            and 0 < size <= limit, 'Invalid release asset')
    split = min(size, 65536)
    data = direct(url, size, (0, split - 1, size), 'application/octet-stream')
    if len(data) == split < size:
        data += direct(url, size, (split, size - 1, size), 'application/octet-stream')
    require(len(data) == size and asset.get('digest') == 'sha256:' + hashlib.sha256(data).hexdigest(),
            'Release digest or size mismatch')
    return data


def signer(apk, jar):
    print("Verifier: Android Build Tools", jar.parents[1].name if isinstance(jar, Path) else "test")
    result = subprocess.run(['java', '-jar', str(jar), 'verify', '--print-certs', str(apk)],
                            capture_output=True, timeout=120)
    require(result.returncode == 0, f'apksigner verification failed (exit {result.returncode})')
    matches = re.findall(rb'^Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F]{64})\s*$',
                         result.stdout, re.MULTILINE)
    require(len(matches) == 1, f'Expected exactly one signer, parsed {len(matches)}')
    require(matches[0].decode().lower() == EXPECTED_SIGNER, 'Unexpected TV signer')


def manifest(release, tag, jar):
    match = re.fullmatch(r'android-tv-v([0-9]+\.[0-9]+\.[0-9]+)', tag)
    require(match and len(match[1]) <= 48 and release['tag_name'] == tag
            and not release['draft'] and not release['prerelease'], 'Not a stable TV release')
    version = match[1]
    filename = f'Movie-{version}-android-tv.apk'
    assets = {a['name']: a for a in release['assets']}
    require(filename in assets and len(assets) == len(release['assets']), 'Missing or ambiguous APK')
    apk = download(assets[filename], tag, filename, LIMIT)
    digest = hashlib.sha256(apk).hexdigest()
    sidecar = filename + '.sha256'
    if sidecar in assets:
        checksum = download(assets[sidecar], tag, sidecar, 1024)
        require(checksum.decode('ascii').split() == [digest, filename], 'Invalid checksum file')
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp)/filename
        path.write_bytes(apk)
        signer(path, jar)
    identity = apk_identity(apk)
    require(identity['edition'] == 'tv' and identity['package'] == PACKAGE
            and identity['versionName'] == version and 0 < identity['versionCode'] <= 2100000000
            and 23 <= identity['minSdk'] <= 100, 'APK edition, version or SDK mismatch')
    with zipfile.ZipFile(io.BytesIO(apk)) as archive:
        info = archive.getinfo('assets/build-identity.json')
        require(info.file_size < 8192, 'Invalid build identity')
        build = json.loads(archive.read(info))
    source = direct(API + '/commits/' + tag, 128, accept='application/vnd.github.sha').decode().strip()
    require(re.fullmatch('[a-f0-9]{40}', source) and build['git_dirty'] is False
            and build['git_commit'] == source, 'Release tag does not match the clean APK source')
    notes = (release.get('body') or '').replace('\r\n', '\n').strip() or 'Movie ' + version + ' · Android TV'
    require(len(notes.encode('utf-16-le')) <= 16000, 'Release notes exceed the TV limit')
    return feed(identity, digest, len(apk), notes)


def proposed(current, candidate, preview):
    require(current['platform'] == candidate['platform'] == 'android-tv'
            and candidate['prerelease'] is False, 'Not a TV update')
    if current['versionCode'] > candidate['versionCode']:
        require(preview, 'Refuse stable downgrade')
        return current
    if current['versionCode'] == candidate['versionCode']:
        require(current == candidate, 'Conflicting update for an existing version code')
        return current
    return candidate


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tag', required=True)
    parser.add_argument('--apksigner-jar', type=Path)
    parser.add_argument('--write', action='store_true')
    args = parser.parse_args()
    require(re.fullmatch(r'android-tv-v[0-9]+\.[0-9]+\.[0-9]+', args.tag), 'Invalid TV tag')
    jar = args.apksigner_jar
    if not jar:
        tools = Path(os.environ['ANDROID_HOME'])/'build-tools'
        versions = [p for p in tools.glob('*/lib/apksigner.jar')
                    if re.fullmatch(r'\d+\.\d+\.\d+', p.parents[1].name)]
        # Use the same verifier generation as the local signed release pipeline.
        supported = [p for p in versions if p.parents[1].name.startswith('35.')]
        require(supported, 'Android Build Tools 35.x is required on the runner')
        jar = max(supported, key=lambda p: tuple(map(int, p.parents[1].name.split('.'))))
    release = json.loads(direct(API + '/releases/tags/' + args.tag, 1024 * 1024))
    candidate = manifest(release, args.tag, jar)
    pending = {}
    for i, name in enumerate(NAMES):
        path = ROOT/'updates'/name
        require(not path.is_symlink(), 'Feed path cannot be a symlink')
        current = json.loads(path.read_text('utf-8'))
        result = proposed(current, candidate, i == 1)
        if result != current:
            pending[path] = (json.dumps(result, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
    if args.write:
        for path, data in pending.items():
            path.write_bytes(data)
    print('Verified Android TV via direct HTTPS:', candidate['versionName'], candidate['versionCode'],
          candidate['sha256'], 'changed feeds:', len(pending), 'write:', args.write)


if __name__ == '__main__':
    main()
