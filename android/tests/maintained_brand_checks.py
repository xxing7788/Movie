"""Movie rename must not turn a same-signed update into a new application."""
from pathlib import Path
import json
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
from android_package_names import package_name
from prepare_github_release import feed, REPOSITORY

checks = 0


def check(ok, label):
    global checks
    if not ok:
        raise AssertionError(label)
    checks += 1


manifest = ET.parse(ROOT / 'android/src/main/AndroidManifest.xml').getroot()
check(manifest.get('package') == 'com.pilipala.marcomovie', 'rename preserves application ID')
check(manifest.find('application').get('{http://schemas.android.com/apk/res/android}label') == 'Movie', 'launcher display name')
check(REPOSITORY == 'xxing7788/Movie', 'actual user-created repository')
versions = json.loads((ROOT / 'android/edition-versions.json').read_text('utf-8'))
for edition, previous in (('tv', 97), ('mobile', 98)):
    platform = 'android-' + edition
    version = versions[platform]
    check(version['versionCode'] > previous, 'upgrade code ' + edition)
    name = package_name(version['versionName'], edition)
    check(name == 'Movie-' + version['versionName'] + '-' + platform + '.apk', 'APK brand ' + edition)
    metadata = feed(dict(edition=edition, package='com.pilipala.marcomovie',
                         minSdk=23, **version), 'a' * 64, 100, 'Synthetic notes')
    check(metadata['platform'] == platform and metadata['url'].endswith('/' + name), 'feed matches actual edition/name')
    check(metadata['url'].startswith('https://github.com/' + REPOSITORY + '/releases/download/'), 'feed never returns to original repository')
for file in ('StartupIntro.java', 'HomeDock.java', 'SettingsScreen.java', 'UpdateScreen.java'):
    source = (ROOT / 'android/src/main/java/com/pilipala/marcomovie' / file).read_text('utf-8')
    check('Marco Movie' not in source, 'primary UI name ' + file)
check('Movie-' in (ROOT / 'android/src/main/java/com/pilipala/marcomovie/UpdateScreen.java').read_text('utf-8'), 'installer UI filename')
update_ui = (ROOT / 'android/src/main/java/com/pilipala/marcomovie/UpdateScreen.java').read_text('utf-8')
check('镜像站' not in update_ui, 'update UI must not advertise the removed mirror')
check('marcotv.wlj9919.top' not in update_ui, 'old mirror hostname removed from update UI')
check('GitHub 官方' in update_ui and '同仓库' in update_ui, 'actual maintained update source explained')
print('ALL PASS maintained_brand_checks:', checks, '; no TV/network/signing')
