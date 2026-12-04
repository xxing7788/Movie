"""Offline fail-closed update/sampling tests. All device/tool processes are fakes.
The final separate real offline-plan check must inspect the actual signed APK.
"""
from pathlib import Path
import copy
import argparse
import importlib.util
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT/'scripts'))
import tv_update as update
import collect_tv_resource_snapshot as sampler
import build_tv_search_update_probe as probe_builder


def done(text='', code=0, stderr=''):
    return subprocess.CompletedProcess([], code, text.encode(), stderr.encode())


class FakeTools:
    def __init__(self, new, old=None):
        self.new = new
        self.old = old or new
        self.calls = []

    def inspect(self, path, name, alignment=False):
        self.calls.append((str(path), name, alignment))
        return dict(self.old if name == 'installed-before' else self.new)


class CandidateFixture:
    def __init__(self, path):
        self.root = path/'project'
        source = self.root/'android/src/main/java/A.java'
        source.parent.mkdir(parents=True)
        source.write_text('class A {}', 'utf-8')
        self.script = self.root/'scripts/x.py'
        self.script.parent.mkdir()
        self.script.write_text('# synthetic source', 'utf-8')
        self.full = self.root/'android/build/run/full'
        self.full.mkdir(parents=True)
        self.verified = self.root/'android/build/verified/verification.json'
        self.verified.parent.mkdir()
        self.verification = {'results':{'test-fixture':{'exit_code':0}},
                             'dex_sha256':{'classes.dex':__import__('hashlib').sha256(b'fake dex').hexdigest()}}
        self.verified.write_text(json.dumps(self.verification), 'utf-8')
        (self.full/'dex').mkdir()
        (self.full/'dex/classes.dex').write_bytes(b'fake dex')
        (self.full/'classes.jar').write_bytes(b'fake jar')
        (self.full/'engineering-checks.log').write_text('fake engineering', 'utf-8')
        self.apk = self.full/'dist/tv.apk'
        self.apk.parent.mkdir()
        self.native = 'lib/armeabi-v7a/fake.so'
        self.zip()
        snapshot = update.source_snapshot(self.root)
        (self.full/'source-inputs.json').write_text(json.dumps(snapshot), 'utf-8')
        self.meta = {'package':update.PACKAGE, 'version_code':97, 'version':'0.6.1',
                     'min_sdk':23, 'signer_sha256':update.EXPECTED_SIGNER}
        self.release = {**self.meta, 'apk':'tv.apk', 'sha256':update.sha(self.apk), 'bytes':self.apk.stat().st_size,
                        **{key:True for key in ('local_full_build_complete','signature_verified','zipalign_verified','full_function_gate','offline')},
                        'source_inputs_sha256':update.sha(self.full/'source-inputs.json'),
                        'verification_report':str(self.verified), 'verification_report_sha256':update.sha(self.verified),
                        'generated_jar_sha256':update.sha(self.full/'classes.jar'),
                        'generated_dex_sha256':{'classes.dex':update.sha(self.full/'dex/classes.dex')},
                        'engineering_checks_log_sha256':update.sha(self.full/'engineering-checks.log'),
                        'features':{'tv':{'native_sha256':{self.native:__import__('hashlib').sha256(b'native').hexdigest()}}}}
        self.receipt = self.full/'release-validation.json'
        self.pipeline = self.full.parent/'pipeline-validation.json'
        self.publish()
        self.tools = FakeTools(self.meta)

    def zip(self, dex=b'fake dex', native=b'native'):
        with zipfile.ZipFile(self.apk, 'w') as z:
            z.writestr('classes.dex', dex)
            z.writestr(self.native, native)
            z.writestr('AndroidManifest.xml', b'fake manifest')

    def publish(self):
        self.receipt.write_text(json.dumps(self.release), 'utf-8')
        self.pipeline.write_text(json.dumps({'complete':True,'release_validation':str(self.receipt),
            'release_validation_sha256':update.sha(self.receipt),'verification':str(self.verified)}), 'utf-8')

    def validate(self):
        # The existing real validate_verified gate has its own negative suite.
        # Here only that gate is stubbed so receipt/input/APK bindings are tested.
        with patch.object(update, 'validate_verified', return_value=(self.verification, [])):
            return update.candidate(self.root, self.pipeline, None, self.tools)


class ArtifactBindingChecks(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.fixture = CandidateFixture(Path(self.temp.name))

    def test_complete_bound_candidate(self):
        f = self.fixture
        self.assertEqual(f.validate()['sha256'], update.sha(f.apk))
        self.assertEqual(f.tools.calls[0][1:], ('candidate',True))

    def test_changed_receipt_rejected_before_any_tool(self):
        f = self.fixture
        f.receipt.write_text('{}','utf-8')
        with self.assertRaisesRegex(RuntimeError,'receipt hash'):f.validate()
        self.assertFalse(f.tools.calls)

    def test_each_full_build_gate_required(self):
        f = self.fixture
        original = dict(f.release)
        for key in ('local_full_build_complete','signature_verified','zipalign_verified','full_function_gate','offline'):
            with self.subTest(key=key):
                f.release={**original,key:False};f.publish()
                with self.assertRaises(RuntimeError):f.validate()

    def test_removed_or_added_or_changed_input_rejected(self):
        f = self.fixture
        original=f.script.read_bytes()
        f.script.write_text('changed','utf-8')
        with self.assertRaisesRegex(RuntimeError,'source/build inputs'):f.validate()
        f.script.write_bytes(original)
        extra=f.script.with_name('new.py');extra.write_text('new','utf-8')
        with self.assertRaisesRegex(RuntimeError,'source/build inputs'):f.validate()
        extra.unlink();f.script.unlink()
        with self.assertRaisesRegex(RuntimeError,'source/build inputs'):f.validate()

    def test_snapshot_and_report_bindings_required(self):
        f=self.fixture
        path=f.full/'source-inputs.json';original=path.read_bytes();path.write_text('{}','utf-8')
        with self.assertRaises(RuntimeError):f.validate()
        path.write_bytes(original);f.verified.write_text('{}','utf-8')
        with self.assertRaisesRegex(RuntimeError,'report binding'):f.validate()

    def test_full_jar_dex_and_engineering_evidence_required(self):
        f=self.fixture
        for name in ('classes.jar','dex/classes.dex','engineering-checks.log'):
            with self.subTest(name=name):
                path=f.full/name;original=path.read_bytes();path.write_bytes(b'changed')
                with self.assertRaises(RuntimeError):f.validate()
                path.write_bytes(original)
        (f.full/'dex/classes2.dex').write_bytes(b'extra')
        with self.assertRaisesRegex(RuntimeError,'DEX changed'):f.validate()

    def test_candidate_copy_must_equal_actual_tv_artifact(self):
        f=self.fixture
        copy=f.apk.with_name('copy.apk');copy.write_bytes(b'mobile or stale apk')
        with patch.object(update,'validate_verified',return_value=(f.verification,[])):
            with self.assertRaisesRegex(RuntimeError,'TV APK differs'):update.candidate(f.root,f.pipeline,copy,f.tools)

    def test_packaged_dex_must_match_generated_dex(self):
        f=self.fixture;f.zip(dex=b'wrong dex');f.release.update(sha256=update.sha(f.apk),bytes=f.apk.stat().st_size);f.publish()
        with self.assertRaisesRegex(RuntimeError,'Packaged DEX'):f.validate()

    def test_full_dex_must_be_the_regression_tested_code(self):
        f=self.fixture
        f.verification['dex_sha256']={'classes.dex':'f'*64}
        with self.assertRaisesRegex(RuntimeError,'regression-tested DEX'):f.validate()

    def test_packaged_native_feature_contract_required(self):
        f=self.fixture;f.zip(native=b'wrong native');f.release.update(sha256=update.sha(f.apk),bytes=f.apk.stat().st_size);f.publish()
        with self.assertRaisesRegex(RuntimeError,'native features'):f.validate()

    def test_actual_metadata_and_signer_not_just_json_claim(self):
        f=self.fixture
        for key,value in [('version_code',98),('min_sdk',14),('signer_sha256','f'*64),('package','wrong.package')]:
            with self.subTest(key=key):
                f.tools.new={**f.meta,key:value}
                with self.assertRaisesRegex(RuntimeError,'Actual APK metadata'):f.validate()

    def test_metadata_parsing_refuses_ambiguous_packages_signers(self):
        raw="package: name='com.pilipala.marcomovie' versionCode='97' versionName='0.6.1'\nsdkVersion:'23'\n"
        self.assertEqual(update.package_info(raw)['version_code'],97)
        with self.assertRaises(RuntimeError):update.package_info(raw+raw)
        cert='Signer #1 certificate SHA-256 digest: '+update.EXPECTED_SIGNER+'\n'
        self.assertEqual(update.signer_digest(cert),update.EXPECTED_SIGNER)
        with self.assertRaises(RuntimeError):update.signer_digest(cert+cert)

    def test_native_tools_use_relative_ascii_filename_with_unicode_cwd(self):
        directory=Path(self.temp.name)/'中文目录';directory.mkdir()
        sdk=directory/'sdk';jdk=directory/'jdk';out=directory/'logs'
        (sdk/'lib').mkdir(parents=True);(jdk/'bin').mkdir(parents=True);out.mkdir()
        suffix='.exe'if os.name=='nt'else''
        for path in (sdk/('aapt'+suffix),sdk/('zipalign'+suffix),jdk/'bin'/('java'+suffix),sdk/'lib/apksigner.jar'):path.write_bytes(b'fake tool')
        apk=directory/'中文影片应用.apk';apk.write_bytes(b'public apk only')
        tools=update.LocalTools(sdk,jdk,out)
        results=[done("package: name='com.pilipala.marcomovie' versionCode='97' versionName='0.6.1'\nsdkVersion:'23'\n"),
                 done('Signer #1 certificate SHA-256 digest: '+update.EXPECTED_SIGNER+'\n'),done('')]
        with patch.object(update.subprocess,'run',side_effect=results)as run:
            meta=tools.inspect(apk,'candidate',alignment=True)
        self.assertEqual(meta['signer_sha256'],update.EXPECTED_SIGNER)
        for call in run.call_args_list:
            self.assertEqual(call.kwargs['cwd'],out.resolve())
            self.assertEqual(call.args[0][-1],'candidate-input.apk')
        self.assertEqual((out/'candidate-input.apk').read_bytes(),apk.read_bytes())


class FakeDevice(update.Device):
    def __init__(self, apk, old_version=97):
        super().__init__('fake-adb', '192.168.1.100:5555')
        self.apk=Path(apk);self.old=b'old signed APK';self.installed=False;self.calls=[]
        self.uid=10123;self.new_uid=10123;self.version=old_version;self.new_version=97
        self.install_code=0;self.install_message='Success\n';self.timeout_install=False
        self.sdk='23';self.abis='armeabi-v7a,armeabi';self.changed=False;self.package_reads=0

    def run(self,*args,timeout=20):
        args=tuple(map(str,args));self.calls.append(args)
        if args[0] in ('connect','get-state'):return done('device' if args[0]=='get-state' else 'connected to '+self.address)
        if args==('shell','pm','path',update.PACKAGE):return done('package:/data/app/com.pilipala.marcomovie-1/base.apk')
        if args==('shell','dumpsys','package',update.PACKAGE):
            self.package_reads+=1
            uid=self.new_uid if self.installed else self.uid
            return done('  userId='+str(uid)+'\n  versionCode='+str(self.new_version if self.installed else self.version)+' minSdk=23 targetSdk=28\n')
        if args[:2]==('shell','sha256sum'):
            value=update.sha(self.apk) if self.installed else __import__('hashlib').sha256(self.old).hexdigest()
            if self.changed and self.package_reads>1:value='f'*64
            return done(value+'  '+args[2])
        if args[:2]==('shell','getprop'):
            return done(self.sdk if args[2]=='ro.build.version.sdk' else self.abis)
        if args[0]=='pull':Path(args[2]).write_bytes(self.old);return done('1 file pulled')
        if args[0]=='install':
            if self.timeout_install:raise subprocess.TimeoutExpired(['fake'],timeout)
            if self.install_code==0 and 'Success' in self.install_message:self.installed=True
            return done(self.install_message,self.install_code)
        raise AssertionError('Unexpected device command: '+repr(args))


class InstallChecks(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.output=Path(self.temp.name);self.apk=self.output/'candidate.apk';self.apk.write_bytes(b'new signed APK')
        self.selected={'apk':str(self.apk),'sha256':update.sha(self.apk),'version_code':97,'min_sdk':23,'signer_sha256':update.EXPECTED_SIGNER}
        self.meta={'package':update.PACKAGE,'version_code':97,'version':'0.6.1','min_sdk':23,'signer_sha256':update.EXPECTED_SIGNER}
        self.device=FakeDevice(self.apk);self.tools=FakeTools(self.meta);self.state={'installed':False,'install_attempted':False};self.saved=[]

    def run_install(self):
        return update.install(self.device,self.selected,self.tools,self.output,self.state,lambda:self.saved.append(copy.deepcopy(self.state)))

    def mutations(self):return [c for c in self.device.calls if c[0]=='install']

    def test_overlay_verified_same_uid_and_backup(self):
        self.run_install()
        self.assertTrue(self.state['installed'])
        self.assertEqual(self.mutations(),[('install','-r',str(self.apk))])
        self.assertTrue((self.output/'installed-before.apk').is_file())
        self.assertTrue(self.state['backup']['ordinary_reinstall_rollback_same_version'])
        self.assertTrue(any(s.get('install_outcome')=='pending_or_unknown' for s in self.saved))
        self.assertFalse(any('uninstall' in c or 'clear' in c or 'content' in c or 'am' in c or 'input' in c for c in self.device.calls))

    def test_wrong_installed_signature_never_installs(self):
        self.tools.old={**self.meta,'signer_sha256':'f'*64}
        with self.assertRaisesRegex(RuntimeError,'Installed signer'):self.run_install()
        self.assertFalse(self.mutations());self.assertFalse(self.state['installed'])

    def test_backup_must_not_be_overwritten(self):
        path=self.output/'installed-before.apk';path.write_bytes(b'prior backup')
        with self.assertRaisesRegex(RuntimeError,'not be overwritten'):self.run_install()
        self.assertEqual(path.read_bytes(),b'prior backup');self.assertFalse(self.mutations())

    def test_downgrade_refused_without_pull_or_install(self):
        self.device.version=98
        with self.assertRaisesRegex(RuntimeError,'Downgrade refused'):self.run_install()
        self.assertFalse(any(c[0]in('pull','install')for c in self.device.calls))

    def test_unsupported_tv_sdk_or_abi_refused(self):
        for sdk,abis in [('22','armeabi-v7a'),('23','arm64-v8a')]:
            with self.subTest(sdk=sdk,abis=abis):
                self.device=FakeDevice(self.apk);self.device.sdk=sdk;self.device.abis=abis
                with self.assertRaisesRegex(RuntimeError,'SDK/ABI'):self.run_install()
                self.assertFalse(self.mutations())

    def test_backup_and_tv_changed_preinstall_never_install(self):
        self.device.changed=True
        with self.assertRaisesRegex(RuntimeError,'changed before upgrade'):self.run_install()
        self.assertFalse(self.mutations())

    def test_install_policy_failure_does_not_change_policy_or_retry(self):
        self.device.install_code=1;self.device.install_message='Failure [INSTALL_FAILED_VERIFICATION_FAILURE]'
        with self.assertRaisesRegex(RuntimeError,'no policy override'):self.run_install()
        self.assertEqual(len(self.mutations()),1);self.assertFalse(self.state['installed'])
        self.assertEqual(self.state['install_outcome'],'failed_or_unconfirmed')

    def test_timeout_is_unknown_not_retried_or_claimed_success(self):
        self.device.timeout_install=True
        with self.assertRaises(subprocess.TimeoutExpired):self.run_install()
        self.assertEqual(self.state['install_outcome'],'pending_or_unknown')
        self.assertFalse(self.state['installed']);self.assertEqual(len(self.mutations()),1)

    def test_post_install_wrong_uid_is_failure_not_automatic_rollback(self):
        self.device.new_uid=10124
        with self.assertRaisesRegex(RuntimeError,'Post-install'):self.run_install()
        self.assertFalse(self.state['installed']);self.assertEqual(len(self.mutations()),1)

    def test_split_or_injected_package_paths_refused(self):
        for raw in ['package:/data/app/a/base.apk\npackage:/data/app/a/split.apk',
                    'package:/data/app/x;rm.apk','package:/data/app/../base.apk']:
            with self.subTest(raw=raw),patch.object(self.device,'text',return_value=raw):
                with self.assertRaises(RuntimeError):self.device.package()

    def test_every_real_driver_command_is_exactly_targeted(self):
        device=update.Device('fake-adb','192.168.1.100:5555')
        with patch.object(update.subprocess,'run',return_value=done('device')) as run:
            device.run('get-state')
            self.assertEqual(run.call_args.args[0],['fake-adb','-s','192.168.1.100:5555','get-state'])
            self.assertNotIn('shell',run.call_args.kwargs)


class CommandBoundaryChecks(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup);self.root=Path(self.temp.name)
        self.adb=self.root/'fake-adb.exe';self.adb.write_bytes(b'not executable')

    def arguments(self):
        return ['--pipeline',str(self.root/'input/pipeline.json'),'--sdk',str(self.root/'sdk'),'--jdk',str(self.root/'jdk'),'--out',str(self.root/'out')]

    def test_no_device_command_without_confirmation(self):
        for mode in ('install','sample'):
            with self.subTest(mode=mode),patch.object(update.subprocess,'run')as run,context_stderr():
                with self.assertRaises(SystemExit)as ex:update.main(self.arguments()+['--mode',mode,'--adb',str(self.adb),'--device','192.168.1.100:5555'])
                self.assertEqual(ex.exception.code,2);run.assert_not_called()
                self.assertFalse((self.root/'out').exists())

    def test_default_plan_never_constructs_device(self):
        fake={'apk':'fake','sha256':'a'*64}
        with patch.object(update,'LocalTools'),patch.object(update,'candidate',return_value=fake),patch.object(update,'Device')as device,patch.object(update.subprocess,'run')as run,context_stdout():
            self.assertEqual(update.main(self.arguments()),0);device.assert_not_called();run.assert_not_called()
        record=update.read(self.root/'out/operation.json')
        self.assertFalse(record['tv_commands_started']);self.assertTrue(record['complete']);self.assertFalse(record['installed'])

    def test_invalid_target_or_unknown_implicit_connect_refused(self):
        for value in ('','192.168.1.100','192.168.1.100:0','8.8.8.8:5555','127.0.0.1:5555','192.168.1.100:5555;id'):
            with self.subTest(value=value):
                with self.assertRaises(ValueError):update.require_window('install',True,value,self.adb)
        with patch.object(update.subprocess,'run')as run,context_stderr():
            with self.assertRaises(SystemExit):update.main(self.arguments()+['--connect-once'])
            run.assert_not_called()

    def test_source_or_existing_output_not_overwritten(self):
        for path in (update.ROOT,update.ROOT/'scripts/new-output',self.root):
            with self.subTest(path=path):
                with self.assertRaises(ValueError):update.output_directory(path)

    def test_failed_local_validation_never_constructs_device(self):
        with patch.object(update,'LocalTools'),patch.object(update,'candidate',side_effect=RuntimeError('changed input')),patch.object(update,'Device')as device:
            with self.assertRaisesRegex(RuntimeError,'changed input'):update.main(self.arguments()+['--mode','install','--confirm-tv-available','--adb',str(self.adb),'--device','192.168.1.100:5555'])
            device.assert_not_called()
        report=update.read(self.root/'out/operation.json');self.assertFalse(report['complete']);self.assertFalse(report['tv_commands_started'])

    def test_sampling_role_mismatch_prevents_resource_queries(self):
        fake=FakeDevice(self.adb)
        with patch.object(update,'LocalTools'),patch.object(update,'candidate',return_value={'sha256':'f'*64}),patch.object(update,'Device',return_value=fake),patch.object(update,'collect')as collect:
            with self.assertRaisesRegex(RuntimeError,'sampling role'):update.main(self.arguments()+['--mode','sample','--confirm-tv-available','--adb',str(self.adb),'--device','192.168.1.100:5555','--scenario','home_idle','--sample-role','candidate'])
            collect.assert_not_called()


class SamplerChecks(unittest.TestCase):
    def test_complete_summary_old_and_new_columns_and_crlf(self):
        for ending in ('\n','\r\n'):
            for rss in (False, True):
                raw=ending.join(label+': '+str(i)+((' '+str(i+100))if rss and name not in ('private_other','system')else'')
                                 for i,(name,label)in enumerate(sampler.SUMMARY_LABELS.items(),1))
                raw+=ending+' TOTAL PSS: 28 TOTAL RSS: 500 TOTAL SWAP PSS: 4'+ending
                values=sampler.memory_values(raw)
                self.assertEqual(values['summary_sum_kib'],28)
                self.assertEqual(values['summary_minus_total_kib'],0)
                self.assertEqual(values['code_pss_kib'],3)
                self.assertEqual(values['system_pss_kib'],7)
                self.assertEqual(values['total_rss_kib'],500)
                self.assertEqual(values['total_swap_pss_kib'],4)
                self.assertIsNone(values['total_swap_kib'])
                self.assertEqual(values['java_heap_rss_kib'],101 if rss else None)

    def test_legacy_total_and_swap_are_distinct(self):
        for total in (' TOTAL 123 2 3 4\n',' TOTAL: 123 TOTAL SWAP (KB): 7\n'):
            values=sampler.memory_values(total)
            self.assertEqual(values['total_pss_kib'],123)
            self.assertIsNone(values['total_swap_pss_kib'])
            self.assertIsNone(values['summary_sum_kib'])
        self.assertEqual(sampler.memory_values('TOTAL: 123 TOTAL SWAP (KB): 7\n')['total_swap_kib'],7)

    def test_unknown_duplicate_or_malformed_not_zero_or_guessed_remainder(self):
        raw=' Java Heap: 3\n Native Heap: 5\n Graphics: 0\n TOTAL PSS: 123\n'
        values=sampler.memory_values(raw)
        self.assertIsNone(values['private_other_pss_kib'])
        self.assertIsNone(values['summary_minus_total_kib'])
        self.assertEqual(values['graphics_pss_kib'],0)
        self.assertIsNone(sampler.memory_values(raw+' Java Heap: 4\n')['java_heap_pss_kib'])
        self.assertIsNone(sampler.memory_values('TOTAL PSS: 1.5\n')['total_pss_kib'])
        self.assertIsNone(sampler.memory_values(raw+raw)['total_pss_kib'])

    def test_numeric_table_separate_from_summary_no_raw_urls_exported(self):
        raw=' Native Heap 800 700 0 5 900 600 300\n Native Heap: 700\n Stack 99 30 N/A 0\n URL https://private.invalid/secret\n .so mmap 30 12 0 0\n'
        values=sampler.memory_values(raw)
        self.assertEqual(values['native_heap_pss_kib'],700) # not detailed PSS 800
        self.assertEqual(values['memory_table_numeric_rows']['Native Heap'],[800,700,0,5,900,600,300])
        self.assertEqual(values['memory_table_numeric_rows']['Stack'],[99,30,None,0])
        self.assertNotIn('private.invalid',json.dumps(values))
        self.assertNotIn('secret',json.dumps(values))

    def test_all_summary_components_required_and_negative_driver_remainder_preserved(self):
        raw='\n'.join(label+': '+('10'if name=='system'else'-1')for name,label in sampler.SUMMARY_LABELS.items())+'\nTOTAL PSS: 4\n'
        self.assertEqual(sampler.memory_values(raw)['summary_minus_total_kib'],0)
        values=sampler.memory_values(raw.replace('Code: -1','Code: N/A'))
        self.assertIsNone(values['summary_sum_kib'])

    def driver(self,pids=None,fail_memory=False,fail_fds=False):
        ids=iter(pids or ['42']*20);calls=[]
        def run(*args):
            calls.append(args)
            if args==('get-state',):return done('device')
            if args[:2]==('shell','pidof'):return done(next(ids))
            if args[:3]==('shell','dumpsys','meminfo'):return done(' Java Heap: 1\n Native Heap: 2\n Graphics: 3\n TOTAL PSS: 6\n',1 if fail_memory else 0)
            if args[:3]==('shell','ls','-1'):return done('0\n1\n',1 if fail_fds and str(args[-1]).endswith('/fd') else 0)
            raise AssertionError(args)
        return run,calls

    def test_readonly_complete_samples(self):
        run,calls=self.driver();report=sampler.collect(run,2,1,'192.168.1.100:5555',sleep=lambda _:None)
        self.assertTrue(report['complete']);self.assertEqual(len(report['samples']),2)
        self.assertEqual(report['samples'][0]['total_pss_kib'],6);self.assertEqual(report['samples'][0]['threads'],2)
        self.assertFalse(report['installed_launched_played_or_audio_changed'])
        self.assertFalse(any(c[0]in('install','connect')or'am'in c or'input'in c for c in calls))

    def test_metrics_failure_is_null_not_zero_or_stale_stdout(self):
        run,_=self.driver(fail_memory=True,fail_fds=True);report=sampler.collect(run,1,1,'192.168.1.100:5555')
        self.assertIsNone(report['samples'][0]['total_pss_kib']);self.assertIsNone(report['samples'][0]['file_descriptors'])
        self.assertEqual(report['metric_observation_counts']['total_pss_kib'],0)
        self.assertEqual(report['metric_observation_counts']['threads'],1)
        self.assertEqual(report['samples'][0]['memory_table_numeric_rows'],{})
        self.assertEqual(report['metric_observation_counts']['system_pss_kib'],0)

    def test_process_changes_during_row_discard_mixed_metrics(self):
        run,_=self.driver(pids=['42','42','43']);report=sampler.collect(run,1,1,'192.168.1.100:5555')
        self.assertFalse(report['complete']);self.assertTrue(report['process_changed']);self.assertEqual(report['samples'],[])
        self.assertEqual(report['stop_reason'],'main_process_changed_during_row')

    def test_initial_multiple_or_missing_pid_is_not_an_arbitrary_choice(self):
        for raw in ('','42 43','0'):
            with self.subTest(raw=raw):
                run,_=self.driver(pids=[raw])
                with self.assertRaises(RuntimeError):sampler.collect(run,1,1,'192.168.1.100:5555')

    def test_bounds_checked_before_any_query(self):
        for n,t in ((0,1),(121,1),(1,0),(1,31),(1,float('nan'))):
            with self.subTest(n=n,t=t),patch.object(sampler.subprocess,'run')as run:
                with self.assertRaises(ValueError):sampler.collect(run,n,t,'192.168.1.100:5555')
                run.assert_not_called()


class ProbeBuildChecks(unittest.TestCase):
    def test_probe_signer_uses_shared_strict_parser_including_windows_crlf(self):
        raw='Signer #1 certificate SHA-256 digest: '+update.EXPECTED_SIGNER+'\r\n'
        self.assertEqual(probe_builder.signer_digest(raw),update.EXPECTED_SIGNER)
        with self.assertRaises(RuntimeError):probe_builder.signer_digest(raw+raw)

    def test_import_does_not_build_or_read_password(self):
        spec=importlib.util.spec_from_file_location('probe_import_check',ROOT/'scripts/build_tv_search_update_probe.py')
        module=importlib.util.module_from_spec(spec)
        with patch.object(subprocess,'run')as run,patch.object(Path,'mkdir')as mkdir:
            spec.loader.exec_module(module)
        run.assert_not_called();mkdir.assert_not_called()

    def test_missing_password_rejected_before_tools(self):
        with patch.dict(os.environ,{},clear=True),patch.object(probe_builder,'validate_verified')as gate,patch.object(subprocess,'run')as run,context_stderr():
            with self.assertRaises(SystemExit):probe_builder.main(['--verified','fake','--out',str(ROOT/'android/build/unused-probe-output')])
        gate.assert_not_called();run.assert_not_called()

    def test_unsafe_existing_output_and_duplicate_entries_refused(self):
        with patch.dict(os.environ,{'MARCOMOVIE_KEY_PASSWORD':'synthetic-test-value'}),patch.object(probe_builder,'validate_verified')as gate,patch.object(subprocess,'run')as run,context_stderr():
            for path in (ROOT/'scripts/new-output',ROOT/'android/build'):
                with self.assertRaises(SystemExit):probe_builder.main(['--verified','fake','--out',str(path)])
            with self.assertRaises(SystemExit):probe_builder.main(['--verified','fake','--out',str(ROOT/'android/build/unused-probe-output'),'--instrumentation','TvSearchUpdateProbe'])
        gate.assert_not_called();run.assert_not_called()

    def test_union_inspection_never_allows_production_shadowing(self):
        with tempfile.TemporaryDirectory()as temporary:
            folder=Path(temporary);production=folder/'prod.jar';probe=folder/'probe.jar'
            with zipfile.ZipFile(production,'w')as z:z.writestr('A.class',b'production')
            with zipfile.ZipFile(probe,'w')as z:z.writestr('B.class',b'probe')
            probe_builder.merge_for_check(production,probe,folder/'check.jar')
            with zipfile.ZipFile(folder/'check.jar')as z:self.assertEqual(set(z.namelist()),{'A.class','B.class'})
            with zipfile.ZipFile(probe,'w')as z:z.writestr('A.class',b'shadow')
            with self.assertRaisesRegex(RuntimeError,'shadows production'):
                probe_builder.merge_for_check(production,probe,folder/'refused.jar')


def context_stderr():
    return __import__('contextlib').redirect_stderr(io.StringIO())


def context_stdout():
    return __import__('contextlib').redirect_stdout(io.StringIO())


def sampler_baseline(path, mode):
    spec=importlib.util.spec_from_file_location('previous_sampler',path)
    previous=importlib.util.module_from_spec(spec);spec.loader.exec_module(previous)
    with tempfile.TemporaryDirectory()as temporary:
        output=Path(temporary)/'old-samples.json'
        pid_reads=0
        moved=False
        def adb(arguments,**ignored):
            nonlocal pid_reads,moved
            command=arguments[3:]  # actual old script always begins adb -s exact-device
            if arguments[1:3]!=['-s','192.168.1.100:5555']:raise AssertionError('old sampler lost explicit target')
            if command==['get-state']:return done('device')
            if command[:2]==['shell','pidof']:
                pid_reads+=1
                if mode=='ambiguous':return done('42 43')
                return done('43' if moved else '42')
            if command[:3]==['shell','dumpsys','meminfo']:return done(' TOTAL PSS: 999\n',1 if mode=='meminfo' else 0)
            if command[:2]==['shell','ls']:
                if mode=='restart' and command[-1].endswith('/fd'):moved=True
                return done('0\n1\n')
            raise AssertionError('Unexpected command in negative control')
        argv=['old-sampler','--adb','fake-adb','--device','192.168.1.100:5555','--confirm-tv-available',
              '--samples','1','--interval','1','--out',str(output)]
        rejected=False
        with patch.object(sys,'argv',argv),patch.object(previous.subprocess,'run',side_effect=adb),context_stdout():
            try:previous.main()
            except RuntimeError:rejected=True
        if mode=='ambiguous':
            if not rejected:raise AssertionError('sampler must reject ambiguous main-process identity')
        elif mode=='restart':
            if update.read(output)['samples']:raise AssertionError('sampler must discard a row spanning process restart')
        elif mode=='meminfo':
            if update.read(output)['samples'][0]['total_pss_kib']is not None:raise AssertionError('failed meminfo must not export stale stdout as valid memory')


if __name__=='__main__':
    if '--baseline-sampler'in sys.argv:
        parser=argparse.ArgumentParser();parser.add_argument('--baseline-sampler',type=Path,required=True)
        parser.add_argument('--case',choices=('restart','ambiguous','meminfo'),required=True)
        args=parser.parse_args();sampler_baseline(args.baseline_sampler,args.case)
    else:unittest.main(verbosity=2)
