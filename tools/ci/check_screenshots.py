#!/usr/bin/env python3
"""Checks a screen-tour picture set: every shot in the tour's shot list is there, at both sizes, as a PNG that
decodes, and the folder holds no other picture (no FAILED one, nothing elsewhere in the tree).

Usage: check_screenshots.py <folder>
<folder> holds normal/ and largest/ directly or below it (the emulator run's artifact layout, or the JVM tour's
app/build/screen-tour). The expected names are the TourShot names in
app/src/test/ui/java/com/kramttocs/lubelink/quality/ScreenTourShots.kt. A picture passes when its signature is right, every
chunk's CRC matches, it has the shape the tour's two writers produce (one 13-byte IHDR first, 8-bit RGB or RGBA,
compression and filter method 0, no interlace; before the image data at most one each of sRGB and sBIT, each with its
exact length and valid values, and no other chunk; consecutive image data chunks; IEND last with
nothing after it), the image data inflates with nothing after the stream to exactly the size the header needs, every
row's filter byte is 0 to 4, its size is at least 100 x 100, every picture of one size folder has the same width and
height (all are full-screen captures), and Java's image reader (javax.imageio, tools/ci/DecodePngs.java) decodes every
row. Every file named *.png in any letter case anywhere under <folder> must be one of the expected pictures, and
nothing under <folder> may be a symbolic link (file or directory). Exits 0 only when
all of that holds.
"""
import os
import pathlib
import re
import shutil
import struct
import subprocess
import sys
import zlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
SHOTS = ROOT / 'app/src/test/ui/java/com/kramttocs/lubelink/quality/ScreenTourShots.kt'
SIZES = ('normal', 'largest')
# Both renderers write 8-bit RGB (emulator) or RGBA (JVM): IHDR, sRGB, sBIT, IDAT, IEND.
CHANNELS = {2: 3, 6: 4}
DECODER = ROOT / 'tools/ci/DecodePngs.java'


def expected_names():
    return re.findall(r'TourShot\("([^"]+)"', SHOTS.read_text(encoding='utf-8'))


def ancillary_problem(kind, body, colour):
    """None when an allowed ancillary chunk has its exact length and valid values, else what is wrong. Only the two
    the tour's writers write are allowed (sRGB, sBIT); any other, however well formed, fails, so a writer that starts
    writing one is noticed and listed here on purpose."""
    if kind == b'sRGB':
        return None if len(body) == 1 and body[0] <= 3 else f'sRGB of {len(body)} bytes or intent {body[:1].hex()}'
    if kind == b'sBIT':
        return None if len(body) == CHANNELS[colour] and all(1 <= v <= 8 for v in body) else f'sBIT {body.hex()}'
    return f'chunk {kind!r}, which the tour\'s writers do not write'


def decode_problem(path):
    data = path.read_bytes()
    if not data.startswith(b'\x89PNG\r\n\x1a\n'):
        return 'not a PNG'
    pos, idat, header, kinds = 8, b'', None, []
    while pos < len(data):
        if pos + 8 > len(data):
            return 'truncated chunk header'
        length, kind = struct.unpack('>I4s', data[pos:pos + 8])
        body = data[pos + 8:pos + 8 + length]
        crc = data[pos + 8 + length:pos + 12 + length]
        if len(body) != length or len(crc) != 4:
            return f'truncated {kind!r} chunk'
        if zlib.crc32(kind + body) & 0xffffffff != struct.unpack('>I', crc)[0]:
            return f'bad CRC in {kind!r}'
        if not kinds:
            if kind != b'IHDR' or length != 13:
                return f'first chunk is {kind!r} of {length} bytes, not a 13-byte IHDR'
            header = struct.unpack('>IIBBBBB', body)
            width, height, depth, colour, compression, filter_method, interlace = header
            if compression != 0 or filter_method != 0:
                return f'non-standard compression method {compression} or filter method {filter_method}'
            if colour not in CHANNELS or depth != 8 or interlace:
                return f'colour type {colour}, bit depth {depth}, interlace {interlace}: the tour writes 8-bit RGB or RGBA'
        elif kind == b'IHDR':
            return 'a second IHDR'
        elif kind == b'IDAT':
            idat += body   # any other chunk after the first IDAT is refused below, so the IDATs are consecutive
        elif kind == b'IEND':
            kinds.append(kind)
            break
        elif b'IDAT' in kinds:
            return f'chunk {kind!r} after the image data'
        elif kind in kinds:
            return f'a second {kind!r}'
        else:
            why = ancillary_problem(kind, body, header[3])
            if why:
                return why
        kinds.append(kind)
        pos += 12 + length
    if header is None or not idat:
        return 'no image header or data'
    if kinds[-1] != b'IEND' or pos + 12 != len(data):
        return 'no IEND chunk at the end, or bytes after it'
    width, height, depth, colour = header[:4]
    if width < 100 or height < 100:
        return f'only {width} x {height} pixels'
    stream = zlib.decompressobj()
    try:
        raw = stream.decompress(idat) + stream.flush()
    except zlib.error as e:
        return f'image data does not inflate: {e}'
    if not stream.eof or stream.unused_data:
        return 'image data stream is cut short or followed by extra bytes'
    row = width * CHANNELS[colour]
    need = height * (1 + row)
    if len(raw) != need:
        return f'image data {len(raw)} bytes, {need} expected'
    bad = [y for y in range(height) if raw[y * (1 + row)] > 4]
    return f'row {bad[0]} has filter type {raw[bad[0] * (1 + row)]}' if bad else None


def size_of(path):
    return struct.unpack('>II', path.read_bytes()[16:24])


def main(folder):
    names = expected_names()
    if not names:
        return [f'no TourShot names found in {SHOTS}']
    problems = []
    expected_paths = set()
    for size in SIZES:
        dirs = [d for d in pathlib.Path(folder).rglob(size) if d.is_dir()]
        if len(dirs) != 1:
            problems.append(f'{size}/: {len(dirs)} folders found, 1 expected')
            continue
        present = {p.name for p in dirs[0].glob('*.png')}
        sound = []
        for name in names:
            if f'{name}.png' not in present:
                problems.append(f'{size}/{name}.png missing' + (' (FAILED picture instead)'
                                                                 if f'{name}-FAILED.png' in present else ''))
            else:
                why = decode_problem(dirs[0] / f'{name}.png')
                if why:
                    problems.append(f'{size}/{name}.png does not decode: {why}')
                else:
                    sound.append(name)
        sizes = {size_of(dirs[0] / f'{n}.png') for n in sound}
        if len(sizes) > 1:
            problems.append(f'{size}/: pictures of different sizes {sorted(sizes)}')
        expected_paths.update(dirs[0] / f'{n}.png' for n in names)
    # No link anywhere under the folder: a linked file or directory is read, and uploaded, from somewhere else, and a
    # linked directory's pictures would escape the inventory below. A folder that cannot be read fails the check.
    # The folder itself too: os.walk always enters the folder it is given, link or not.
    links = ['. (the folder itself)'] if pathlib.Path(folder).is_symlink() else []
    for root, dirs, files in os.walk(folder, followlinks=False,
                                     onerror=lambda e: problems.append(f'could not read {e.filename}: {e.strerror}')):
        links += [str((pathlib.Path(root) / n).relative_to(folder)) for n in dirs + files
                  if (pathlib.Path(root) / n).is_symlink()]
    if links:
        problems.append(f'links under {folder} (their files are elsewhere): {sorted(links)}')
    # Every picture anywhere under the folder must be an expected one: the whole tree is what CI uploads.
    extra = sorted(str(p.relative_to(folder)) for p in pathlib.Path(folder).rglob('*')
                   if p.name.lower().endswith('.png') and (p not in expected_paths or p.is_symlink()))
    if extra:
        problems.append(f'unexpected pictures under {folder}: {extra}')
    # Every expected picture that passed the checks above is decoded in full by Java's own image reader.
    readable = [p for p in sorted(expected_paths) if p.exists()]
    java = shutil.which('java')
    if not java:
        problems.append('no java on PATH to decode the pictures with (tools/ci/DecodePngs.java)')
    elif readable:
        done = subprocess.run([java, str(DECODER), *map(str, readable)], capture_output=True, text=True)
        decoded = [line for line in done.stdout.splitlines() if line.startswith('OK ')]
        problems += [f'Java could not decode {line[5:]}' for line in done.stdout.splitlines() if line.startswith('FAIL ')]
        if done.returncode != 0 or len(decoded) != len(readable):
            problems.append(f'Java decoded {len(decoded)} of {len(readable)} pictures (exit {done.returncode})'
                            + (f': {done.stderr.strip()[-300:]}' if not decoded else ''))
    print(f'Tour pictures: {len(names)} shots x {len(SIZES)} sizes expected in {folder}')
    return problems


if __name__ == '__main__':
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    found = main(sys.argv[1])
    for p in found:
        print(f'FAIL: {p}')
    if found:
        sys.exit(1)
    print('Tour pictures: all present and decodable')
