"""Bounded local Git admission checks, NOT a complete credential/security audit.

Findings contain paths/categories only, never matching credential values.
No network, key generation, signing, ADB, or tracked-file mutation.
"""
from pathlib import Path
import argparse
import ast
import json
import re
import subprocess

PRIVATE_SUFFIXES = {'.p12', '.pfx', '.jks', '.keystore', '.apk', '.idsig', '.log', '.diff'}
MAX_FILE_BYTES = 16 * 1024 * 1024
MAX_TOTAL_BYTES = 128 * 1024 * 1024
MAX_FILES = 20000
PATTERNS = {
    'private_key': re.compile(rb'-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----'),
    'github_PAT': re.compile(rb'\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{50,})\b'),
    'AWS_access_key': re.compile(rb'\bAKIA[0-9A-Z]{16}\b'),
}


def inspect_file(relative, data):
    path = Path(relative)
    kinds = []
    parts = set(path.parts)
    if (path.suffix.lower() in PRIVATE_SUFFIXES or path.name == '.env' or path.name.startswith('.env.')
            or path.name.endswith(('.local.json', '.local.env')) or 'private' in parts
            or path.name == 'movie-private-keys.json' or path.name.startswith('.movie-private-')
            or path.parts[:3] == ('extensions', 'catpaw-service', 'state')
            or '__pycache__' in parts or 'tools' in parts or 'node_modules' in parts
            or (len(path.parts) > 1 and path.parts[:2] == ('android', 'build'))):
        kinds.append('private_or_generated_file')
    for kind, pattern in PATTERNS.items():
        if pattern.search(data):
            kinds.append(kind)
    if path.suffix == '.py':
        try:
            tree = ast.parse(data.decode('utf-8-sig'))
        except (SyntaxError, UnicodeError):
            kinds.append('unreviewable_python_source')
        else:
            for node in ast.walk(tree):
                if (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
                        and node.func.attr in ('setdefault', 'getenv', 'get') and len(node.args) > 1
                        and isinstance(node.args[0], ast.Constant) and isinstance(node.args[0].value, str)
                        and any(word in node.args[0].value.upper() for word in ('PASSWORD', 'PRIVATE_KEY', 'ACCESS_TOKEN'))
                        and isinstance(node.args[1], ast.Constant) and node.args[1].value):
                    kinds.append('literal_credential_default')
    return sorted(set(kinds))


def check_repository(root):
    root = Path(root).resolve()
    if not (root / '.git').exists():
        raise ValueError('Project-owned Git repository required, not its parent workspace')
    top = subprocess.run(['git', '-C', str(root), 'rev-parse', '--show-toplevel'], check=True,
                         capture_output=True, text=True, timeout=10).stdout.strip()
    if Path(top).resolve() != root:
        raise ValueError('Wrong Git root')
    names = subprocess.run(['git', '-C', str(root), 'ls-files', '--stage', '-z'], check=True,
                           stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10).stdout
    findings = []
    count = 0
    entries = []
    for encoded in names.split(b'\0'):
        if not encoded:
            continue
        header, encoded_name = encoded.split(b'\t', 1)
        mode, oid, stage = header.decode('ascii').split()
        name = encoded_name.decode('utf-8')
        path = root / name
        if stage != '0' or mode not in ('100644', '100755') or path.is_symlink() or not path.resolve().is_relative_to(root):
            findings.append({'file': name, 'kinds': ['nonregular_or_external_file']})
            continue
        if len(oid) not in (40, 64) or any(c not in '0123456789abcdef' for c in oid):
            raise ValueError('Invalid index object')
        entries.append((name, oid))
    if len(entries) > MAX_FILES:
        raise ValueError('Index exceeds bounded admission scan')
    query = ''.join(oid + '\n' for _, oid in entries).encode('ascii')
    sizes = subprocess.run(['git', '-C', str(root), 'cat-file', '--batch-check'], input=query,
                           check=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=30).stdout.splitlines()
    if len(sizes) != len(entries):
        raise ValueError('Index object inventory incomplete')
    declared = []
    for (_, oid), line in zip(entries, sizes):
        actual, kind, size = line.decode('ascii').split()
        if actual != oid or kind != 'blob' or not size.isdigit():
            raise ValueError('Index object inventory invalid')
        declared.append(int(size))
    if any(size > MAX_FILE_BYTES for size in declared) or sum(declared) > MAX_TOTAL_BYTES:
        raise ValueError('Index content exceeds bounded admission scan')
    # Scan staged blobs, not working files: cleaning a file after staging must not
    # hide a credential still present in the commit's index.
    payload = subprocess.run(['git', '-C', str(root), 'cat-file', '--batch'], input=query,
                             check=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=30).stdout
    at = 0
    for (name, oid), size in zip(entries, declared):
        end = payload.find(b'\n', at)
        expected = (oid + ' blob ' + str(size)).encode('ascii')
        if end < 0 or payload[at:end] != expected or len(payload) < end + size + 2:
            raise ValueError('Index blob stream invalid')
        data = payload[end + 1:end + 1 + size]
        at = end + size + 2
        if payload[at - 1:at] != b'\n':
            raise ValueError('Index blob framing invalid')
        count += 1
        kinds = inspect_file(name, data)
        if kinds:
            findings.append({'file': name, 'kinds': kinds})
    if at != len(payload):
        raise ValueError('Unexpected index blob tail')
    return {'passed': count > 0 and not findings, 'tracked_files_checked': count, 'findings': findings,
            'scope': 'known private/generated files, key formats and literal credential defaults; not exhaustive secret detection',
            'network_or_device_commands': False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1])
    args = parser.parse_args()
    result = check_repository(args.root)
    print(json.dumps(result, ensure_ascii=True, indent=2))
    return 0 if result['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
