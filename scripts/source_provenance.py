"""Deterministic source identity and honest, root-bound local Git metadata.

The source id is NOT an APK checksum, a signature, or device acceptance evidence.
"""
from pathlib import Path
import hashlib
import json
import subprocess


def canonical_source_digest(inputs):
    if not isinstance(inputs, dict) or not inputs:
        raise ValueError('Nonempty source-input manifest required')
    for name, digest in inputs.items():
        if not isinstance(name, str) or not isinstance(digest, str) or len(digest) != 64 or any(c not in '0123456789abcdef' for c in digest):
            raise ValueError('Invalid source-input manifest')
    payload = json.dumps(inputs, sort_keys=True, ensure_ascii=True, separators=(',', ':')).encode('utf-8')
    return hashlib.sha256(payload).hexdigest()


def repository_state(root):
    root = Path(root).resolve()
    result = {'git_present': (root / '.git').exists(), 'git_commit': None, 'git_dirty': None}
    if not result['git_present']:
        return result  # No repository does NOT mean a clean working tree.
    try:
        def git(*args):
            return subprocess.run(['git', '-C', str(root), *args], check=True,
                                  stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10).stdout
        top = Path(git('rev-parse', '--show-toplevel').decode('utf-8').strip()).resolve()
        if top != root:
            return result  # Never attach the parent workspace's commit to this project.
        commit = git('rev-parse', '--verify', 'HEAD').decode('ascii').strip()
        if len(commit) not in (40, 64) or any(c not in '0123456789abcdef' for c in commit):
            return result
        result.update(git_commit=commit, git_dirty=bool(git('status', '--porcelain=v1', '-z', '--untracked-files=normal')))
    except (OSError, subprocess.SubprocessError, UnicodeError, ValueError):
        pass  # Unknown remains None; never fabricate clean or a commit.
    return result


def build_identity(root, inputs):
    digest = canonical_source_digest(inputs)
    return {'schema': 1, 'build_id': 'src-' + digest[:16], 'source_sha256': digest,
            **repository_state(root)}


def write_identity(path, identity):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(identity, sort_keys=True, ensure_ascii=True, indent=2) + '\n', encoding='utf-8')
