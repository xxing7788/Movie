"""Actual host, owned fixture only: no TV, account data, downloads or external network."""
from pathlib import Path
import importlib.util,shutil,sys,tempfile,unittest,urllib.error
ROOT=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('catpaw_host_fixture',ROOT/'scripts/test_catpaw_host.py')
mod=importlib.util.module_from_spec(spec);spec.loader.exec_module(mod)
if '--before' in sys.argv or '--before-cdn' in sys.argv:
    with tempfile.TemporaryDirectory(prefix='bili-durl-old-host-')as temporary:
        old=Path(temporary);folder=old/'shared/catpaw';folder.mkdir(parents=True)
        selected='catpaw-bili-cdn-before'if '--before-cdn'in sys.argv else 'catpaw-bili-durl-before'
        shutil.copyfile(ROOT/'android/tests/fixtures'/selected/'host.cjs',folder/'host.cjs')
        shutil.copyfile(ROOT/'shared/catpaw/fetch.cjs',folder/'fetch.cjs')
        mod.ROOT=old;cls=mod.HostChecks;cls.setUpClass()
        try:
            method='test_bili_provider_CDN_and_nondefault_port_keep_range'if '--before-cdn'in sys.argv else 'test_bili_durl_redirect_preserves_range_and_container'
            case=cls(method)
            try:
                if '--before-cdn'in sys.argv:
                    with case.get(case.bili_path(116),Range='bytes=0-15')as response:
                        if response.status!=206:raise RuntimeError('Unexpected CDN control status')
                else:case.test_bili_durl_redirect_preserves_range_and_container()
            except urllib.error.HTTPError as error:
                if error.code!=500:raise
                print('Bili API-provided CDN and port must not be rejected'if '--before-cdn'in sys.argv else 'Bili successful single-durl must survive DASH-only service',flush=True)
                raise SystemExit(1)
            raise RuntimeError('Old host unexpectedly accepted single-durl')
        finally:cls.tearDownClass()
else:
    result=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(mod.HostChecks))
    raise SystemExit(0 if result.wasSuccessful()else 1)
