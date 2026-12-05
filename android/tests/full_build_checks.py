"""Offline engineering regression checks; synthetic artifacts, no compiler/ADB/network."""
from pathlib import Path
import hashlib
import importlib
import io
import json
import os
import struct
import sys
import tempfile
import types
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT/'scripts'))
import android_build_support as support
import android_feature_gate as gate


def zipped(names):
    out = io.BytesIO()
    with zipfile.ZipFile(out, 'w') as z:
        for n in names:
            z.writestr(n, b'synthetic')
    return out.getvalue()


def elf32():
    ident = b'\x7fELF'+bytes([1, 1, 1])+b'\0'*9
    return struct.pack('<16sHHIIIIIHHHHHH', ident, 3, 40, 1, 0, 52, 0, 0, 52, 32, 1, 0, 0, 0) + struct.pack('<IIIIIIII', 1, 0, 0, 0, 84, 84, 5, 16384)


def elf_needed(name):
    data = bytearray(512)
    ident = b'\x7fELF'+bytes([1, 1, 1])+b'\0'*9
    struct.pack_into('<16sHHIIIIIHHHHHH', data, 0, ident, 3, 40, 1, 0, 52, 0, 0, 52, 32, 2, 0, 0, 0)
    struct.pack_into('<IIIIIIII', data, 52, 1, 0, 0, 0, 512, 512, 5, 16384)
    struct.pack_into('<IIIIIIII', data, 84, 2, 116, 116, 0, 32, 32, 6, 4)
    text=b'\0'+name.encode()+b'\0'
    for i, row in enumerate([(1,1),(5,148),(10,len(text)),(0,0)]):struct.pack_into('<II',data,116+8*i,*row)
    data[148:148+len(text)] = text
    return bytes(data)


class ArtifactChecks(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = Path(self.tmp.name)/'cache/artifact.zip'
        self.env = patch.dict(os.environ, {'MARCOMOVIE_BUILD_ONLINE':'0'})
        self.env.start(); self.addCleanup(self.env.stop)
        self.digest = hashlib.sha256(b'checked-data').hexdigest()

    def test_offline_missing_never_opens_network(self):
        with patch.object(support.urllib.request, 'build_opener') as opener:
            with self.assertRaisesRegex(RuntimeError, 'no download attempted'):
                support.fetch_verified(self.path, 'https://invalid.example/a', self.digest)
            opener.assert_not_called()
        self.assertFalse(self.path.parent.exists())

    def test_cache_hit_and_corruption_fail_without_download(self):
        self.path.parent.mkdir(); self.path.write_bytes(b'checked-data')
        with patch.object(support.urllib.request, 'build_opener') as opener:
            self.assertEqual(self.path, support.fetch_verified(self.path, 'https://invalid.example/a', self.digest))
            self.path.write_bytes(b'corrupt')
            with self.assertRaisesRegex(RuntimeError, 'digest mismatch'):
                support.fetch_verified(self.path, 'https://invalid.example/a', self.digest)
            opener.assert_not_called()
        self.assertEqual(self.path.read_bytes(), b'corrupt')

    def online(self, data):
        class Response(io.BytesIO):
            status = 200
            def geturl(self): return 'https://invalid.example/a'
        opener = types.SimpleNamespace(open=lambda *a, **kw:Response(data))
        return patch.object(support.urllib.request, 'build_opener', return_value=opener)

    def test_explicit_online_is_direct_and_atomic(self):
        with patch.dict(os.environ, {'MARCOMOVIE_BUILD_ONLINE':'1','HTTPS_PROXY':'http://synthetic.invalid'}):
            with patch.object(support.urllib.request, 'ProxyHandler', wraps=support.urllib.request.ProxyHandler) as proxy, self.online(b'checked-data'):
                support.fetch_verified(self.path, 'https://invalid.example/a', self.digest)
                proxy.assert_called_once_with({})
            self.assertEqual(os.environ['HTTPS_PROXY'], 'http://synthetic.invalid')
        self.assertEqual(self.path.read_bytes(), b'checked-data')
        self.assertEqual(list(self.path.parent.iterdir()), [self.path])

    def test_online_bad_digest_or_empty_has_no_final_artifact(self):
        with patch.dict(os.environ, {'MARCOMOVIE_BUILD_ONLINE':'1'}):
            for body in (b'wrong', b''):
                with self.online(body), self.assertRaises(RuntimeError):
                    support.fetch_verified(self.path, 'https://invalid.example/a', self.digest)
                self.assertFalse(self.path.exists())
                self.assertEqual(list(self.path.parent.iterdir()), [])

    def test_online_timeout_does_not_fallback(self):
        opener = types.SimpleNamespace(open=lambda *a, **kw: (_ for _ in ()).throw(TimeoutError('synthetic')))
        with patch.dict(os.environ, {'MARCOMOVIE_BUILD_ONLINE':'1'}), patch.object(support.urllib.request, 'build_opener', return_value=opener) as factory:
            with self.assertRaises(TimeoutError):
                support.fetch_verified(self.path, 'https://invalid.example/a', self.digest)
            self.assertEqual(factory.call_count, 1)
        self.assertFalse(self.path.exists())

    def test_insecure_download_rejected(self):
        with patch.dict(os.environ, {'MARCOMOVIE_BUILD_ONLINE':'1'}), self.assertRaisesRegex(ValueError, 'HTTPS'):
            support.fetch_verified(self.path, 'http://invalid.example/a', self.digest)

    def test_output_cannot_overwrite_source_or_dependency_cache(self):
        for path in (ROOT, ROOT.parent, ROOT/'android/src/build', ROOT/'scripts/out', ROOT/'tools/out'):
            with patch.dict(os.environ, {'MARCOMOVIE_BUILD_OUTPUT':str(path)}), self.assertRaises(ValueError):
                support.build_root()
        cache = Path(self.tmp.name)/'dependencies'
        with patch.dict(os.environ, {'MARCOMOVIE_DEPENDENCIES_ROOT':str(cache),'MARCOMOVIE_BUILD_OUTPUT':str(cache/'build')}), self.assertRaises(ValueError):
            support.build_root()

    def test_apk_metadata_order_and_mtime_are_reproducible(self):
        root=Path(self.tmp.name);resources=root/'resources.apk';dex=root/'dex';dex.mkdir()
        with zipfile.ZipFile(resources,'w') as archive:
            archive.writestr('z.txt',b'z');archive.writestr('a.txt',b'a')
        (dex/'classes.dex').write_bytes(b'synthetic-dex')
        support.write_apk(resources,root/'one.apk',dex,{'lib/x.so':b'x'})
        os.utime(dex/'classes.dex',(1890000000,1890000000))
        support.write_apk(resources,root/'two.apk',dex,{'lib/x.so':b'x'})
        self.assertEqual((root/'one.apk').read_bytes(),(root/'two.apk').read_bytes())
        with zipfile.ZipFile(root/'one.apk') as archive:
            self.assertEqual(archive.namelist(),sorted(archive.namelist()))
            self.assertTrue(all(x.date_time==(1980,1,1,0,0,0) for x in archive.infolist()))


class FeatureChecks(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name); (self.root/'android').mkdir(); (self.root/'shared/catpaw').mkdir(parents=True)
        spec = json.loads((ROOT/'android/full-feature-contract.json').read_text('utf-8'))
        spec['tvbox_input_sha256'] = {'android/tvbox-native/armeabi-v7a/libplayer.so':hashlib.sha256(elf32()).hexdigest()}
        (self.root/'android/full-feature-contract.json').write_text(json.dumps(spec))
        listing = {'files':[{'name':'drpy-test.js','bytes':4,'sha256':hashlib.sha256(b'drpy').hexdigest()}]}
        (self.root/'shared/catpaw/drpy-assets.json').write_text(json.dumps(listing))
        self.assets = {n:b'synthetic' for n in spec['required_assets']}
        self.assets.update({'catpaw/drpy-assets.json':json.dumps(listing).encode(),'catpaw/drpy-test.js':b'drpy'})
        (self.root/'shared/live').mkdir()
        (self.root/'shared/live/user-tivi.txt').write_bytes(b'synthetic-live')
        self.assets['live/user-tivi.txt'] = b'synthetic-live'
        for name, members in spec['zip_members'].items(): self.assets[name]=zipped(members)
        self.assets['python-native/lib-dynload-armeabi-v7a.zip'] = zipped(['_ssl.cpython-311.so','_socket.cpython-311.so','_sqlite3.cpython-311.so'])
        self.native = {'lib/armeabi-v7a/'+n:elf32() for n in spec['native_names']}

    def validate(self):
        return gate._validate(self.native, self.assets.__getitem__, 'tv', self.root)

    def test_complete_set_passes(self):
        self.assertEqual(len(self.validate()['native_sha256']), 30)

    def test_each_runtime_or_decoder_missing_fails(self):
        for name in list(self.native):
            data = self.native.pop(name)
            with self.assertRaisesRegex(RuntimeError, 'libraries missing'): self.validate()
            self.native[name] = data

    def test_wrong_elf_architecture_fails(self):
        key = 'lib/armeabi-v7a/libnode.so'; data = bytearray(self.native[key]);data[18:20]=struct.pack('<H',183);self.native[key]=bytes(data)
        with self.assertRaisesRegex(RuntimeError, 'ABI mismatch'): self.validate()

    def test_tvbox_unreviewed_bytes_fail(self):
        key = 'lib/armeabi-v7a/libplayer.so';self.native[key]+=b'changed'
        with self.assertRaisesRegex(RuntimeError, 'reviewed pin'): self.validate()

    def test_python_dependency_or_ssl_missing_fails(self):
        for name in ('python-native/site-packages.zip','python-native/lib-dynload-armeabi-v7a.zip'):
            original=self.assets[name]; self.assets[name]=zipped(['unrelated.py'])
            with self.assertRaisesRegex(RuntimeError, 'Incomplete Python'): self.validate()
            self.assets[name]=original

    def test_changed_drpy_fails(self):
        self.assets['catpaw/drpy-test.js'] = b'changed'
        with self.assertRaisesRegex(RuntimeError, 'DRPY runtime'): self.validate()

    def test_packaged_native_substitution_fails(self):
        apk=self.root/'fixture.apk'
        with zipfile.ZipFile(apk, 'w') as archive:
            for n,d in self.native.items():archive.writestr(n,d)
            for n,d in self.assets.items():archive.writestr('assets/'+n,d)
        gate.validate_apk(apk,'tv',self.root,self.native)
        self.native['lib/armeabi-v7a/libnode.so']+=b'changed'
        with self.assertRaisesRegex(RuntimeError, 'differ from build output'):gate.validate_apk(apk,'tv',self.root,self.native)

    def test_host_path_dependency_rejected(self):
        self.native['lib/armeabi-v7a/libmarco_python.so'] = elf_needed('D:\\host\\libpython3.11.so')
        with self.assertRaisesRegex(RuntimeError, 'host/absolute path'):self.validate()

    def test_bare_dependency_resolves_per_abi(self):
        self.native['lib/armeabi-v7a/libmarco_python.so'] = elf_needed('libpython3.11.so')
        self.assertEqual(gate.needed_libraries(self.native['lib/armeabi-v7a/libmarco_python.so']),['libpython3.11.so'])
        self.validate()
        self.native['lib/armeabi-v7a/libmarco_python.so'] = elf_needed('libmissing.so')
        with self.assertRaisesRegex(RuntimeError, 'runtime dependency missing'):self.validate()

    def test_omitted_or_changed_live_catalog_rejected(self):
        self.assets.pop('live/user-tivi.txt')
        with self.assertRaisesRegex(RuntimeError, 'asset missing'):self.validate()
        self.assets['live/user-tivi.txt']=b'changed'
        with self.assertRaisesRegex(RuntimeError, 'runtime asset differs'):self.validate()

    def test_python_archive_metadata_is_deterministic(self):
        import build_python_android as python
        a=io.BytesIO();b=io.BytesIO()
        for output in (a,b):
            with zipfile.ZipFile(output,'w') as archive:python._zip_bytes(archive,'same.py',b'same-data')
        self.assertEqual(a.getvalue(),b.getvalue())
        with zipfile.ZipFile(io.BytesIO(a.getvalue())) as archive:
            self.assertEqual(archive.getinfo('same.py').date_time,(1980,1,1,0,0,0))


class DependencyScopeChecks(unittest.TestCase):
    def test_tv_keeps_shared_and_armv7_dependencies_only(self):
        from android_build_support import requires_android_dependency
        arm = 'lib/armeabi-v7a/libfixture.so'
        arm64 = 'lib/arm64-v8a/libfixture.so'
        purely_mobile = dict(java_classes=False, native_members=[arm64])
        self.assertFalse(requires_android_dependency(purely_mobile, False))
        self.assertTrue(requires_android_dependency(purely_mobile, True))
        for entry in ({}, dict(native_members=[arm64]), dict(java_classes=False),
                      dict(java_classes=False, native_members=[arm]),
                      dict(java_classes=False, native_members=[arm, arm64])):
            self.assertTrue(requires_android_dependency(entry, False))


class FailurePropagationChecks(unittest.TestCase):
    def test_native_build_scope_is_tv_by_default_and_mobile_is_explicit(self):
        import build_android as builder
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root/'android').mkdir()
            (root/'android/dependencies.json').write_text('[]')
            (root/'android.jar').write_bytes(b'synthetic')
            fake_verify = types.SimpleNamespace(verify=lambda: None)
            for explicit in ('', '1'):
                calls = []
                def at(name, value):
                    def run(*, include_mobile):
                        calls.append((name, include_mobile))
                        return value
                    return run
                def stop(*args):
                    raise RuntimeError('synthetic pre-link stop')
                with patch.dict(os.environ, MARCOMOVIE_INCLUDE_MOBILE=explicit), \
                     patch.dict(sys.modules, prepare_python_html=fake_verify, prepare_python_modules=fake_verify), \
                     patch.multiple(builder, ROOT=root, SRC=root/'android', BUILD=root/'output',
                        ANDROID=root/'android.jar', build_quickjs_deadline=at('quickjs', {}),
                        build_catpaw=at('catpaw', ({}, root/'assets')),
                        assets_for_package=lambda source, native, dest: calls.append((dest.name, True)) or source,
                        build_python_android=at('python', ({}, {}, root/'pytv', root/'pymobile')),
                        validate_feature_set=stop), \
                     patch('source_provenance.build_identity', return_value={}), \
                     patch('source_provenance.write_identity'):
                    with self.assertRaisesRegex(RuntimeError, 'synthetic pre-link stop'):
                        builder.main()
                expected = bool(explicit)
                self.assertEqual([(n, v) for n, v in calls if n in ('quickjs', 'catpaw', 'python')],
                                 [(n, expected) for n in ('quickjs', 'catpaw', 'python')])
                self.assertEqual(('assets-mobile', True) in calls, expected)

    def test_actual_main_aborts_on_each_native_builder_failure(self):
        import build_android as builder
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);(root/'android').mkdir();(root/'android/dependencies.json').write_text('[]');(root/'android.jar').write_bytes(b'synthetic')
            for stage in ('deadline','catpaw','python'):
                def fail(**kwargs): raise RuntimeError('synthetic-native-'+stage)
                fake_verify=types.SimpleNamespace(verify=lambda:None)
                with patch.dict(sys.modules, prepare_python_html=fake_verify,prepare_python_modules=fake_verify), \
                     patch.multiple(builder, ROOT=root, ANDROID=root/'android.jar',
                        build_quickjs_deadline=fail if stage=='deadline' else lambda **kwargs:{},
                        build_catpaw=fail if stage=='catpaw' else lambda **kwargs:({},root/'assets'),
                        assets_for_package=lambda source,native,dest:source,
                        build_python_android=fail if stage=='python' else lambda **kwargs:({}, {}, root/'pytv', root/'pymobile')), \
                     patch.object(builder,'run') as run:
                    with self.assertRaisesRegex(RuntimeError,'synthetic-native-'+stage):builder.main()
                    run.assert_not_called()


if __name__ == '__main__':
    unittest.main(verbosity=2)
