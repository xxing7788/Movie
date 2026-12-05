"""Stage local same-signed GitHub APK assets/feeds; no upload, network or TV access.

Uses the strict full-build verifier, not an arbitrary APK or a diagnostic baseline.
Private signing material is neither read nor copied by this command.
"""
from pathlib import Path
import argparse
import json
import shutil
import zipfile

from android_build_support import sha
from android_package_names import package_name
from repository_guard import check_repository
from source_provenance import repository_state
from sync_movie_mirror import apk_identity
from tv_update import LocalTools, EXPECTED_SIGNER, candidate, output_directory

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = 'xxing7788/Movie'


def feed(identity, digest, size, notes):
    edition = identity['edition']
    if edition not in ('tv', 'mobile') or identity['package'] != 'com.pilipala.marcomovie':
        raise ValueError('Wrong application edition or package')
    version = identity['versionName']
    name = package_name(version, edition)
    platform = 'android-' + edition
    url = f'https://github.com/{REPOSITORY}/releases/download/{platform}-v{version}/{name}'
    if not 0 < size <= 128 * 1024 * 1024 or len(notes) > 8000 or not notes.strip():
        raise ValueError('Invalid release size or notes')
    return dict(schema=1, platform=platform, versionName=version,
                versionCode=identity['versionCode'], minSdk=identity['minSdk'],
                size=size, sha256=digest, url=url, githubUrl=url,
                prerelease=False, notes=notes)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--pipeline', type=Path, required=True)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--jdk', type=Path, required=True)
    parser.add_argument('--notes', type=Path, required=True)
    parser.add_argument('--include-mobile', action='store_true', help='Explicitly also stage mobile (default: TV only)')
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    state = repository_state(ROOT)
    if not state['git_commit'] or state['git_dirty'] is not False:
        raise ValueError('A project-owned clean committed worktree is required')
    if not check_repository(ROOT)['passed']:
        raise ValueError('Repository admission review failed')
    out = output_directory(args.out)
    out.mkdir(parents=True)
    tools = LocalTools(args.sdk, args.jdk, out)
    tv = candidate(ROOT, args.pipeline, None, tools)
    pipeline = json.loads(args.pipeline.read_text('utf-8-sig'))
    release_path = Path(pipeline['release_validation'])
    release = json.loads(release_path.read_text('utf-8-sig'))
    if release.get('git_commit') != state['git_commit'] or release.get('git_dirty') is not False:
        raise ValueError('Build must belong to the current clean commit')
    notes = args.notes.read_text('utf-8').strip()
    plans = []
    fields = [('tv', 'apk', 'sha256', 'bytes')]
    if args.include_mobile:
        fields.append(('mobile', 'mobile_apk', 'mobile_sha256', 'mobile_bytes'))
    for edition, key, digest_key, size_key in fields:
        name = release[key]
        if Path(name).name != name:
            raise ValueError('Unsafe artifact path')
        source = release_path.parent / 'dist' / name
        digest = sha(source)
        if digest != release[digest_key] or source.stat().st_size != release[size_key]:
            raise ValueError('Artifact differs from full-build receipt')
        with zipfile.ZipFile(source) as archive:
            identity = apk_identity(source.read_bytes())
            build_id = json.loads(archive.read('assets/build-identity.json'))
        inspected = tools.inspect(source, 'publish-' + edition, alignment=True)
        if (identity['edition'] != edition or inspected['signer_sha256'] != EXPECTED_SIGNER
                or identity['versionCode'] <= (97 if edition == 'tv' else 98)
                or build_id.get('git_commit') != state['git_commit']
                or build_id.get('git_dirty') is not False):
            raise ValueError('Edition, signer, transition version or build identity mismatch')
        metadata = feed(identity, digest, source.stat().st_size, notes)
        if name != package_name(identity['versionName'], edition):
            raise ValueError('Artifact filename differs from metadata')
        plans.append((source, name, metadata))
    assets = out / 'assets'; assets.mkdir()
    updates = out / 'updates'; updates.mkdir()
    for source, name, metadata in plans:
        shutil.copyfile(source, assets / name)
        if sha(assets / name) != metadata['sha256']:
            raise ValueError('Artifact changed during staging')
        (assets / (name + '.sha256')).write_text(metadata['sha256'] + '  ' + name + '\n', 'ascii')
        for suffix in ('', '-preview'):
            (updates / (metadata['platform'] + suffix + '.json')).write_text(
                json.dumps(metadata, ensure_ascii=False, indent=2) + '\n', 'utf-8')
    receipt = dict(repository=REPOSITORY, git_commit=state['git_commit'],
                   staged=True, uploaded=False, device_acceptance_complete=False,
                   pipeline_sha256=sha(args.pipeline), tv_candidate_sha256=tv['sha256'],
                   artifacts=[m for _, _, m in plans])
    (out / 'publication-plan.json').write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + '\n', 'utf-8')
    print('PASS local staging only; upload and actual update acceptance remain pending')


if __name__ == '__main__':
    main()
