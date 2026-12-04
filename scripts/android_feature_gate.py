"""Fail closed when a full-function build loses runtime bytes or ABI support."""
from pathlib import Path
import hashlib
import io
import json
import struct
import zipfile
from native_elf import inspect_elf


def needed_libraries(data):
    """Read DT_NEEDED via program tables, including ELF with stripped sections."""
    inspect_elf(data)
    wide = data[4] == 2
    header = struct.unpack_from('<16sHHIQQQIHHHHHH' if wide else '<16sHHIIIIIHHHHHH', data)
    programs = [struct.unpack_from('<IIQQQQQQ' if wide else '<IIIIIIII', data, header[5]+i*header[9])
                for i in range(header[10])]
    dynamic = next((p for p in programs if p[0] == 2), None)
    if dynamic is None:
        return []
    offset, length = (dynamic[2], dynamic[5]) if wide else (dynamic[1], dynamic[4])
    size = 16 if wide else 8
    if offset + length > len(data) or length % size:
        raise ValueError('Invalid ELF dynamic table')
    tags = []
    for position in range(offset, offset+length, size):
        tag, value = struct.unpack_from('<QQ' if wide else '<II', data, position)
        if tag == 0:
            break
        tags.append((tag, value))
    needed = [value for tag, value in tags if tag == 1]
    if not needed:
        return []
    address = next((value for tag, value in tags if tag == 5), None)
    count = next((value for tag, value in tags if tag == 10), None)
    if address is None or count is None:
        raise ValueError('Missing ELF dynamic string table')
    table = None
    for p in programs:
        if p[0] != 1:
            continue
        start, virtual, filesz = (p[2], p[3], p[5]) if wide else (p[1], p[2], p[4])
        if virtual <= address and address + count <= virtual + filesz:
            table = data[start+address-virtual:start+address-virtual+count]
            break
    if table is None:
        raise ValueError('ELF string table outside LOAD segments')
    result = []
    for index in needed:
        if index >= len(table) or b'\0' not in table[index:]:
            raise ValueError('Invalid ELF DT_NEEDED name')
        result.append(table[index:].split(b'\0',1)[0].decode('utf-8'))
    return result


def contract(root):
    return json.loads((Path(root)/'android/full-feature-contract.json').read_text('utf-8'))


def validate_feature_set(native, asset_roots, edition, root):
    def asset(name):
        found = [p/name for p in map(Path, asset_roots) if (p/name).is_file()]
        if not found:
            raise RuntimeError('Full-function asset missing: '+name)
        data = found[-1].read_bytes()
        if any(p.read_bytes() != data for p in found):
            raise RuntimeError('Conflicting runtime asset overlays: '+name)
        return data
    return _validate(native, asset, edition, root)


def _validate(native, asset, edition, root):
    spec = contract(root)
    if edition not in ('tv', 'mobile'):
        raise ValueError('Unknown build edition')
    abis = spec[edition+'_abis']
    required = {'lib/'+abi+'/'+name for abi in abis for name in spec['native_names']}
    if not required.issubset(native):
        raise RuntimeError('Full-function native libraries missing: '+', '.join(sorted(required-set(native))))
    hashes = {}
    needed = {}
    for name, data in sorted(native.items()):
        abi = name.split('/')[1]
        if abi not in abis:
            raise RuntimeError('Unexpected packaged ABI: '+abi)
        elf = inspect_elf(data)
        expected = (32, 40) if abi == 'armeabi-v7a' else (64, 183)
        if (elf['bits'], elf['machine']) != expected:
            raise RuntimeError('Native ABI mismatch: '+name)
        hashes[name] = hashlib.sha256(data).hexdigest()
        needed[name] = needed_libraries(data)
        if any('/' in n or '\\' in n or ':' in n or not n for n in needed[name]):
            raise RuntimeError('Native dependency embeds a host/absolute path: '+name)
        system = {'libc.so','libm.so','libdl.so','liblog.so','libandroid.so','libz.so','libstdc++.so',
                  'libOpenSLES.so','libEGL.so','libGLESv2.so','libGLESv3.so','libjnigraphics.so',
                  'libmediandk.so','libaaudio.so','libvulkan.so'}
        missing = [n for n in needed[name] if n not in system and 'lib/'+abi+'/'+n not in native]
        if missing:
            raise RuntimeError('Native runtime dependency missing: '+name+' -> '+', '.join(missing))
    for path, expected in spec['tvbox_input_sha256'].items():
        key = 'lib/'+path.removeprefix('android/tvbox-native/')
        if key in hashes and hashes[key] != expected:
            raise RuntimeError('TVBox input differs from reviewed pin: '+key)
    assets = {}
    def checked(name):
        try:
            data = asset(name)
        except (KeyError, FileNotFoundError) as error:
            raise RuntimeError('Full-function asset missing: '+name) from error
        if not data:
            raise RuntimeError('Empty full-function asset: '+name)
        assets[name] = hashlib.sha256(data).hexdigest()
        return data
    for name in spec['required_assets']:
        checked(name)
    for name, relative in spec.get('source_assets', {}).items():
        if checked(name) != (Path(root)/relative).read_bytes():
            raise RuntimeError('Source-backed runtime asset differs: '+name)
    listing = json.loads(checked('catpaw/drpy-assets.json'))
    reviewed = json.loads((Path(root)/'shared/catpaw/drpy-assets.json').read_text('utf-8'))
    if listing != reviewed:
        raise RuntimeError('DRPY manifest differs from source')
    for entry in listing['files']:
        data = checked('catpaw/'+entry['name'])
        if len(data) != entry['bytes'] or hashlib.sha256(data).hexdigest() != entry['sha256']:
            raise RuntimeError('DRPY runtime bytes differ from manifest: '+entry['name'])
    zips = dict(spec['zip_members'])
    for abi in abis:
        zips['python-native/lib-dynload-'+abi+'.zip'] = [
            '_ssl.cpython-311.so', '_sqlite3.cpython-311.so', '_socket.cpython-311.so']
    for name, members in zips.items():
        with zipfile.ZipFile(io.BytesIO(checked(name))) as archive:
            if archive.testzip() is not None or not set(members).issubset(archive.namelist()):
                raise RuntimeError('Incomplete Python runtime archive: '+name)
    # ARM32 intentionally has no 64-bit capability claim. When present, it must
    # describe the actual packaged Node/JNI/C++ bytes, not a staging folder.
    if 'arm64-v8a' in abis:
        capability = json.loads(checked('catpaw/runtime-capabilities.json'))
        expected = {name: hashes['lib/arm64-v8a/'+name]
                    for name in ('libnode.so', 'libmarco_node.so', 'libc++_shared.so')}
        if capability.get('abis', {}).get('arm64-v8a') != expected:
            raise RuntimeError('Runtime capability does not match packaged libraries')
    return {'edition': edition, 'abis': abis, 'native_sha256': hashes, 'native_needed': needed, 'asset_sha256': assets,
            'scope': 'Presence/ELF architecture/pinned inputs/runtime completeness, not device decoding or whole-APK 16KB support'}


def validate_apk(path, edition, root, expected_native=None):
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)):
            raise RuntimeError('Duplicate APK entries')
        native = {n: archive.read(n) for n in names if n.startswith('lib/') and n.endswith('.so')}
        if expected_native is not None and native != expected_native:
            raise RuntimeError('Packaged native bytes differ from build output')
        return _validate(native, lambda name: archive.read('assets/'+name), edition, root)
