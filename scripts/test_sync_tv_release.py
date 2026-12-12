"""Offline safety/compatibility tests for the public release synchronizer."""
import hashlib
import io
import json
import unittest
import zipfile
from unittest.mock import patch
import sync_tv_release as sync


class ReleaseChecks(unittest.TestCase):
    def setUp(self):
        self.tag = 'android-tv-v1.2.3'
        self.name = 'Movie-1.2.3-android-tv.apk'
        self.release = dict(tag_name=self.tag, draft=False, prerelease=False, body='Notes', assets=[])
        self.source = 'a' * 40
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, 'w') as z:
            z.writestr('assets/build-identity.json', json.dumps(dict(git_dirty=False, git_commit=self.source)))
        self.apk = buf.getvalue()
        self.digest = hashlib.sha256(self.apk).hexdigest()
        self.checksum = (self.digest + '  ' + self.name + '\n').encode()
        for filename, data in [(self.name, self.apk), (self.name + '.sha256', self.checksum)]:
            self.release['assets'].append(dict(name=filename, state='uploaded', size=len(data),
                digest='sha256:' + hashlib.sha256(data).hexdigest(),
                browser_download_url=f'https://github.com/{sync.REPOSITORY}/releases/download/{self.tag}/{filename}'))
        self.identity = dict(edition='tv', package=sync.PACKAGE, versionName='1.2.3', versionCode=180, minSdk=23)

    def build(self):
        def get(url, *args, **kwargs):
            if '/commits/' in url:
                return self.source.encode()
            return self.apk if url.endswith('.apk') else self.checksum
        with patch.object(sync, 'direct', side_effect=get), patch.object(sync, 'signer'), \
                patch.object(sync, 'apk_identity', return_value=self.identity):
            return sync.manifest(self.release, self.tag, None)

    def test_stable_and_legacy(self):
        data = self.build()
        self.assertFalse(data['prerelease'])
        self.assertEqual(data['sha256'], self.digest)
        for preview in [False, True]:
            self.assertEqual(sync.proposed(dict(data, versionCode=100), data, preview), data)
            self.assertEqual(sync.proposed(data, data, preview), data)
            with self.assertRaises(ValueError):
                sync.proposed(dict(data, sha256='f' * 64), data, preview)
        newer = dict(data, versionCode=181, prerelease=True)
        self.assertEqual(sync.proposed(newer, data, True), newer)
        with self.assertRaises(ValueError):
            sync.proposed(dict(data, versionCode=190), data, False)

    def test_wrong_edition_or_build(self):
        for key, value in [('edition', 'mobile'), ('versionName', '1.2.2'), ('package', 'other'),
                           ('minSdk', 22), ('versionCode', 0)]:
            with patch.dict(self.identity, {key: value}), self.assertRaises(ValueError):
                self.build()
        self.source = 'b' * 40
        with self.assertRaises(ValueError):
            self.build()

    def test_unpublished_or_invalid_assets(self):
        for key in ['draft', 'prerelease']:
            with patch.dict(self.release, {key: True}), self.assertRaises(ValueError):
                self.build()
        for key, value in [('state', 'starter'), ('size', 0), ('digest', 'sha256:bad'),
                           ('browser_download_url', 'https://other.invalid/file.apk')]:
            with patch.dict(self.release['assets'][0], {key: value}), self.assertRaises(ValueError):
                self.build()
        self.checksum = b'0' * len(self.checksum)
        with self.assertRaises(ValueError):
            self.build()

    def test_reject_wrong_signer(self):
        with patch.object(sync.subprocess, 'run') as run:
            run.return_value.returncode = 0
            run.return_value.stdout = b'Signer #1 certificate SHA-256 digest: ' + sync.EXPECTED_SIGNER.encode() + b'\n'
            sync.signer('fixture.apk', 'fixture.jar')
            run.return_value.returncode = 1
            with self.assertRaises(ValueError):
                sync.signer('fixture.apk', 'fixture.jar')
            run.return_value.returncode = 0
            run.return_value.stdout = b'Signer #1 certificate SHA-256 digest: ' + b'0' * 64
            with self.assertRaises(ValueError):
                sync.signer('fixture.apk', 'fixture.jar')


if __name__ == '__main__':
    unittest.main()
