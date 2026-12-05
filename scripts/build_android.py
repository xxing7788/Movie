"""Build the independent Marco Movie native preview using an existing Android SDK."""
from signing_config import require_signing_password
from pathlib import Path
import hashlib, json, os, re, subprocess, zipfile, urllib.request
import xml.etree.ElementTree as ET
from build_catpaw_android import build as build_catpaw, assets_for_package
from build_python_android import build as build_python_android
from build_quickjs_deadline import build as build_quickjs_deadline
from android_package_names import package_name, compatibility_alias
from android_build_support import build_root, cache_path, fetch_verified, zip_entry, write_apk, requires_android_dependency
from android_feature_gate import validate_feature_set, validate_apk

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'android/src/main'
BUILD = build_root()
DIST = Path(os.environ.get('MARCOMOVIE_DIST_OUTPUT', str(BUILD/'dist'))).resolve()
if not DIST.is_relative_to(BUILD):
    raise ValueError('Distribution output must remain inside isolated build output')
JDK = Path(os.environ.get('MARCOMOVIE_JDK', os.environ.get('JAVA_HOME', 'missing-jdk')))
SDK = Path(os.environ.get('MARCOMOVIE_BUILD_TOOLS', 'missing-build-tools'))
ANDROID = Path(os.environ.get('MARCOMOVIE_ANDROID_JAR', str(cache_path('tools/android-35/android.jar'))))
ENV = dict(os.environ, JAVA_HOME=str(JDK), PATH=str(JDK/'bin')+os.pathsep+os.environ.get('PATH',''))
# Signing material stays in the existing private local configuration/environment.
# Never introduce a literal signing password into version-controlled source.

def exe(parent,name):
    return parent / (name + ('.exe' if os.name=='nt' else ''))

def run(*args, capture=False):
    r = subprocess.run([str(x) for x in args], cwd=ROOT, env=ENV, check=True, text=True,
                       encoding='utf-8', errors='replace', stdout=subprocess.PIPE if capture else None,
                       stderr=subprocess.STDOUT if capture else None, timeout=300)
    return r.stdout if capture else None

def main():
    include_mobile = os.environ.get('MARCOMOVIE_INCLUDE_MOBILE') == '1'
    from prepare_python_html import verify as verify_python_html
    verify_python_html()
    from prepare_python_modules import verify as verify_python_modules
    verify_python_modules()
    if not ANDROID.is_file():
        raise RuntimeError('Existing compile SDK required: '+str(ANDROID))
    dependencies=[];native_files={};native_files_mobile={};resource_dirs=[];packages=[]
    items=json.loads((ROOT/'android/dependencies.json').read_text(encoding='utf-8'))
    for filename in ('media-dependencies.json','torrent-dependencies.json','decoder-dependencies.json'):
        manifest=ROOT/'android'/filename
        if manifest.exists():items+=json.loads(manifest.read_text(encoding='utf-8'))
    for item in items:
        if not requires_android_dependency(item, include_mobile):
            continue
        jar=cache_path('tools/java-dependencies')/item['url'].rsplit('/',1)[1]
        fetch_verified(jar,item['url'],item['sha256'])
        if hashlib.sha256(jar.read_bytes()).hexdigest()!=item['sha256']:raise RuntimeError('Dependency digest mismatch: '+item['name'])
        if jar.suffix=='.aar':
            unpack=BUILD/'aar'/jar.stem;unpack.mkdir(parents=True,exist_ok=True)
            with zipfile.ZipFile(jar) as z:
                classes=unpack/'classes.jar';classes.write_bytes(z.read('classes.jar'));dependencies.append(classes)
                manifest=ET.fromstring(z.read('AndroidManifest.xml'))
                package=manifest.get('package')
                if package:packages.append(package)
                has_arm64=include_mobile and any(n.startswith('jni/arm64-v8a/') and n.endswith('.so') for n in z.namelist())
                for name in z.namelist():
                    if name.startswith('jni/armeabi-v7a/') and name.endswith('.so'):
                        native_files['lib/'+name[4:]]=z.read(name)
                        if has_arm64:native_files_mobile['lib/'+name[4:]]=z.read(name)
                    if include_mobile and name.startswith('jni/arm64-v8a/') and name.endswith('.so'):
                        native_files_mobile['lib/'+name[4:]]=z.read(name)
                    if name.startswith('res/') and not name.endswith('/'):
                        target=(unpack/name).resolve()
                        if not target.is_relative_to(unpack.resolve()):raise RuntimeError('Invalid AAR resource path')
                        target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(z.read(name))
                if (unpack/'res').exists():resource_dirs.append(unpack/'res')
        else:
            if item.get('java_classes',True):dependencies.append(jar)
            if item.get('native_members'):
                with zipfile.ZipFile(jar) as z:
                    for name in item['native_members']:
                        if not (name.startswith('lib/armeabi-v7a/') or name.startswith('lib/arm64-v8a/')) or not name.endswith('.so'):
                            raise RuntimeError('Unexpected native dependency member')
                        if not include_mobile and name.startswith('lib/arm64-v8a/'):
                            continue
                        data=z.read(name)
                        if name.startswith('lib/armeabi-v7a/'):
                            native_files[name]=data
                            if include_mobile:
                                native_files_mobile[name]=data
                        else:
                            native_files_mobile[name]=data
    # TVBox 内核：真实 ijkplayer 原生库。libplayer.so 会覆盖 libmpv 附带的同名库，
    # 这是由于 APK 中 lib/armeabi-v7a 下不允许同名两份；本方案播放默认走 TVBox 引擎。
    tvbox_native = cache_path('android/tvbox-native')
    for abi in (('armeabi-v7a', 'arm64-v8a') if include_mobile else ('armeabi-v7a',)):
        folder = tvbox_native / abi
        if not folder.is_dir():
            continue
        for so in sorted(folder.glob('*.so')):
            target = 'lib/' + abi + '/' + so.name
            if abi == 'armeabi-v7a':
                native_files[target] = so.read_bytes()
            if include_mobile:
                native_files_mobile[target] = so.read_bytes()
    deadline_files = build_quickjs_deadline(include_mobile=include_mobile)
    native_files.update({k:v for k,v in deadline_files.items() if k.startswith('lib/armeabi-v7a/')})
    if include_mobile:
        native_files_mobile.update({k:v for k,v in deadline_files.items() if k.startswith(('lib/armeabi-v7a/','lib/arm64-v8a/'))})
    catpaw_files, catpaw_assets = build_catpaw(include_mobile=include_mobile)
    native_files.update({k:v for k,v in catpaw_files.items() if k.startswith('lib/armeabi-v7a/')})
    if include_mobile:
        native_files_mobile.update(catpaw_files)
    # Capability filtering must happen AFTER Node/JNI/C++ enter the maps.
    catpaw_tv_assets = assets_for_package(catpaw_assets, native_files, BUILD/'catpaw/assets-tv')
    if include_mobile:
        catpaw_mobile_assets = assets_for_package(catpaw_assets, native_files_mobile, BUILD/'catpaw/assets-mobile')
    python_tv_libs, python_mobile_libs, python_tv_assets, python_mobile_assets = build_python_android(include_mobile=include_mobile)
    native_files.update(python_tv_libs)
    native_files_mobile.update(python_mobile_libs)
    ui_spec_assets = BUILD / 'ui-spec-assets'
    badge_rules_src = ROOT / 'shared/ui-spec/badge-rules.json'
    if badge_rules_src.exists():
        (ui_spec_assets / 'ui-spec').mkdir(parents=True, exist_ok=True)
        (ui_spec_assets / 'ui-spec/badge-rules.json').write_bytes(badge_rules_src.read_bytes())
    live_src = ROOT/'shared/live/user-tivi.txt'
    if live_src.is_file():
        (ui_spec_assets/'live').mkdir(parents=True, exist_ok=True)
        (ui_spec_assets/'live/user-tivi.txt').write_bytes(live_src.read_bytes())
    from build_full_android import source_snapshot
    from source_provenance import build_identity, write_identity
    identity = build_identity(ROOT, source_snapshot(ROOT))
    write_identity(ui_spec_assets/'build-identity.json', identity)
    # Include generated source-backed assets in both editions and every relink.
    ui_spec_asset_args = ['-A', ui_spec_assets] if ui_spec_assets.exists() else []
    validate_feature_set(native_files, [SRC/'assets',catpaw_tv_assets,python_tv_assets,ui_spec_assets], 'tv', ROOT)
    if include_mobile:
        validate_feature_set(native_files_mobile, [SRC/'assets',catpaw_mobile_assets,python_mobile_assets,ui_spec_assets], 'mobile', ROOT)
    for p in (exe(JDK/'bin','java'), exe(SDK,'aapt2'), ANDROID):
        if not p.exists(): raise RuntimeError(f'Required existing tool missing: {p}')
    for folder in (BUILD, BUILD/'classes', BUILD/'dex', DIST): folder.mkdir(parents=True, exist_ok=True)
    boundary = BUILD.resolve()
    for folder, pattern in ((BUILD/'classes','*.class'),(BUILD/'dex','*.dex')):
        for old in folder.rglob(pattern):
            if not old.resolve().is_relative_to(boundary): raise RuntimeError('Generated output leaves build directory')
            old.unlink()
    run(exe(SDK,'aapt2'),'compile','--dir',SRC/'res','-o',BUILD/'resources.zip')
    overlays=[]
    for i,folder in enumerate(resource_dirs):
        resource=BUILD/f'dep-res-{i}.zip';run(exe(SDK,'aapt2'),'compile','--dir',folder,'-o',resource);overlays+=['-R',resource]
    generated=BUILD/'generated';generated.mkdir(exist_ok=True)
    for old in generated.rglob('*.java'):old.unlink()
    extra=['--extra-packages',':'.join(sorted(set(packages)))] if packages else []
    run(exe(SDK,'aapt2'),'link','-o',BUILD/'resources.apk','--manifest',SRC/'AndroidManifest.xml','-I',ANDROID,'-A',SRC/'assets','-A',catpaw_tv_assets,'-A',python_tv_assets,*ui_spec_asset_args,'--java',generated,'--auto-add-overlay',*extra,*overlays,'-R',BUILD/'resources.zip')
    sources=sorted((SRC/'java').rglob('*.java'))+sorted((ROOT/'shared/java').rglob('*.java'))+sorted(generated.rglob('*.java'))
    argfile = BUILD / 'javac-sources.txt'
    argfile.write_text('\n'.join('"' + str(p).replace('\\', '/') + '"' for p in sources) + '\n', encoding='utf-8')
    run(exe(JDK/'bin','javac'),'-encoding','UTF-8','-source','8','-target','8','-Xlint:-options','-classpath',os.pathsep.join(str(p) for p in [ANDROID,*dependencies]),'-d',BUILD/'classes','@'+str(argfile))
    with zipfile.ZipFile(BUILD/'classes.jar','w',zipfile.ZIP_DEFLATED) as z:
        for p in sorted((BUILD/'classes').rglob('*.class')): zip_entry(z,p.relative_to(BUILD/'classes').as_posix(),p.read_bytes())
    run(exe(JDK/'bin','java'),'-cp',SDK/'lib/d8.jar','com.android.tools.r8.D8','--release','--min-api','23','--lib',ANDROID,'--output',BUILD/'dex',BUILD/'classes.jar',*dependencies)
    write_apk(BUILD/'resources.apk',BUILD/'unsigned.apk',BUILD/'dex',native_files)
    run(exe(SDK,'zipalign'),'-f','4',BUILD/'unsigned.apk',BUILD/'aligned.apk')
    require_signing_password(ENV)
    release_mode = os.environ.get('MARCOMOVIE_RELEASE', '') == '1' or 'MARCOMOVIE_SIGNING_KEY' in os.environ
    key=Path(os.environ.get('MARCOMOVIE_SIGNING_KEY',str(BUILD/'private/development.p12')));key.parent.mkdir(parents=True,exist_ok=True)
    if not key.exists():
        if release_mode:
            raise RuntimeError(f'Release/explicit signing key missing; refusing to auto-generate: {key}')
        run(exe(JDK/'bin','keytool'),'-genkeypair','-keystore',key,'-storetype','PKCS12','-alias','marcomovie','-storepass:env','MARCOMOVIE_KEY_PASSWORD','-keypass:env','MARCOMOVIE_KEY_PASSWORD','-keyalg','RSA','-keysize','2048','-validity','10000','-dname','CN=Pilipala, OU=Marco Movie Preview')
    manifest_root=ET.parse(SRC/'AndroidManifest.xml').getroot()
    version=manifest_root.get('{http://schemas.android.com/apk/res/android}versionName')
    version_code=int(manifest_root.get('{http://schemas.android.com/apk/res/android}versionCode','0'))
    edition_versions_file = ROOT / 'android/edition-versions.json'
    edition_versions = json.loads(edition_versions_file.read_text(encoding='utf-8')) if edition_versions_file.exists() else {}
    tv_meta = edition_versions.get('android-tv', {})
    mobile_meta = edition_versions.get('android-mobile', {})
    tv_version = tv_meta.get('versionName', version)
    tv_version_code = int(tv_meta.get('versionCode', version_code))
    mobile_version = mobile_meta.get('versionName', version)
    mobile_version_code = int(mobile_meta.get('versionCode', version_code))
    if tv_version != version or tv_version_code != version_code:
        tv_manifest = BUILD / 'AndroidManifest.tv.xml'
        tv_xml = (SRC / 'AndroidManifest.xml').read_text(encoding='utf-8')
        tv_xml = re.sub(r'android:versionCode="[^"]+"', f'android:versionCode="{tv_version_code}"', tv_xml)
        tv_xml = re.sub(r'android:versionName="[^"]+"', f'android:versionName="{tv_version}"', tv_xml)
        tv_manifest.write_text(tv_xml, encoding='utf-8')
        run(exe(SDK,'aapt2'),'link','-o',BUILD/'resources.apk','--manifest',tv_manifest,'-I',ANDROID,'-A',SRC/'assets','-A',catpaw_tv_assets,'-A',python_tv_assets,*ui_spec_asset_args,'--auto-add-overlay',*extra,*overlays,'-R',BUILD/'resources.zip')
        write_apk(BUILD/'resources.apk',BUILD/'unsigned.apk',BUILD/'dex',native_files)
        run(exe(SDK,'zipalign'),'-f','4',BUILD/'unsigned.apk',BUILD/'aligned.apk')
    version = tv_version
    version_code = tv_version_code
    apk=DIST/package_name(version, 'tv')
    run(exe(JDK/'bin','java'),'-jar',SDK/'lib/apksigner.jar','sign','--ks',key,'--ks-key-alias','marcomovie','--ks-pass','env:MARCOMOVIE_KEY_PASSWORD','--out',apk,BUILD/'aligned.apk')
    tv_feature_evidence=validate_apk(apk,'tv',ROOT,native_files)
    signature=run(exe(JDK/'bin','java'),'-jar',SDK/'lib/apksigner.jar','verify','--verbose','--print-certs',apk,capture=True)
    cert_match=re.search(r'certificate SHA-256 digest:\s*([0-9a-fA-F]{64})',signature)
    signer_sha256=cert_match.group(1).lower() if cert_match else ''
    expected_signer=os.environ.get('MARCOMOVIE_EXPECTED_SIGNER_SHA256','2549f01e89c41201ea171847048228c6df79a7c57fff2ec9a439195c757a80de' if os.environ.get('MARCOMOVIE_RELEASE','')=='1' else '').strip().lower()
    if expected_signer and signer_sha256!=expected_signer:
        raise RuntimeError(f'APK signer certificate mismatch: got {signer_sha256}, expected {expected_signer}')
    alignment=run(exe(SDK,'zipalign'),'-c','4',apk,capture=True)
    badging=run(exe(SDK,'aapt'),'dump','badging',apk,capture=True)
    digest=hashlib.sha256(apk.read_bytes()).hexdigest()
    git_commit = identity['git_commit']
    git_dirty = identity['git_dirty']
    (DIST/(apk.name+'.sha256')).write_text(digest+'  '+apk.name+'\n',encoding='ascii')
    compatibility_alias(apk, version, 'tv')
    if include_mobile:
        mobile_manifest=BUILD/'AndroidManifest.mobile.xml'
        mobile_xml=(SRC/'AndroidManifest.xml').read_text(encoding='utf-8').replace('android:value="tv"','android:value="mobile"').replace('android:icon="@mipmap/mm_tv_launcher"','android:icon="@mipmap/mm_launcher"').replace(' android:banner="@mipmap/mm_tv_banner"','').replace('<category android:name="android.intent.category.LEANBACK_LAUNCHER" />','')
        mobile_xml=re.sub(r'android:versionCode="[^"]+"', f'android:versionCode="{mobile_version_code}"', mobile_xml)
        mobile_xml=re.sub(r'android:versionName="[^"]+"', f'android:versionName="{mobile_version}"', mobile_xml)
        mobile_manifest.write_text(mobile_xml,encoding='utf-8')
        run(exe(SDK,'aapt2'),'link','-o',BUILD/'resources-mobile.apk','--manifest',mobile_manifest,'-I',ANDROID,'-A',SRC/'assets','-A',catpaw_mobile_assets,'-A',python_mobile_assets,*ui_spec_asset_args,'--auto-add-overlay',*extra,*overlays,'-R',BUILD/'resources.zip')
        write_apk(BUILD/'resources-mobile.apk',BUILD/'unsigned-mobile.apk',BUILD/'dex',native_files_mobile)
        run(exe(SDK,'zipalign'),'-f','4',BUILD/'unsigned-mobile.apk',BUILD/'aligned-mobile.apk')
        mobile_apk=DIST/package_name(mobile_version, 'mobile')
        run(exe(JDK/'bin','java'),'-jar',SDK/'lib/apksigner.jar','sign','--ks',key,'--ks-key-alias','marcomovie','--ks-pass','env:MARCOMOVIE_KEY_PASSWORD','--out',mobile_apk,BUILD/'aligned-mobile.apk')
        mobile_signature=run(exe(JDK/'bin','java'),'-jar',SDK/'lib/apksigner.jar','verify','--verbose','--print-certs',mobile_apk,capture=True)
        mobile_cert=re.search(r'certificate SHA-256 digest:\s*([0-9a-fA-F]{64})',mobile_signature)
        if not mobile_cert or mobile_cert.group(1).lower()!=signer_sha256:
            raise RuntimeError('Mobile/TV APK signing identity mismatch')
        run(exe(SDK,'zipalign'),'-c','4',mobile_apk,capture=True)
        mobile_feature_evidence=validate_apk(mobile_apk,'mobile',ROOT,native_files_mobile)
        mobile_digest=hashlib.sha256(mobile_apk.read_bytes()).hexdigest()
        (DIST/(mobile_apk.name+'.sha256')).write_text(mobile_digest+'  '+mobile_apk.name+'\n',encoding='ascii')
        compatibility_alias(mobile_apk, mobile_version, 'mobile')
    (BUILD/'apk-signature.txt').write_text(signature,encoding='utf-8')
    (BUILD/'apk-badging.txt').write_text(badging,encoding='utf-8')
    result={'apk':apk.name,'sha256':digest,'bytes':apk.stat().st_size,'signature_verified':True,'signer_sha256':signer_sha256,'zipalign_verified':True,'package':'com.pilipala.marcomovie','version':version,'version_code':version_code,'git_commit':git_commit,'git_dirty':git_dirty,'min_sdk':23,'target_sdk':28,'device_install_tested':False,'device_playback_tested':False,'signing':'release-verified signing key' if expected_signer else 'independent local development key; not a store release'}
    result['editions'] = ['tv']
    result['features'] = {'tv':tv_feature_evidence}
    if include_mobile:
        result['editions'].append('mobile')
        result['features']['mobile'] = mobile_feature_evidence
        result.update(mobile_apk=mobile_apk.name, mobile_sha256=mobile_digest,
                      mobile_bytes=mobile_apk.stat().st_size, mobile_version=mobile_version,
                      mobile_version_code=mobile_version_code)
    result['full_function_gate']=True
    result['build_identity']=identity
    result['offline']=os.environ.get('MARCOMOVIE_BUILD_ONLINE')!='1'
    (BUILD/'build-validation.json').write_text(json.dumps(result,indent=2),encoding='utf-8')
    print(json.dumps(result,indent=2))

if __name__=='__main__':main()
