#!/usr/bin/env python3
"""Verify reviewed model metadata and, optionally, every file in a local archive."""
import argparse
import hashlib
import json
import tarfile
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--archive', type=Path, help='Already downloaded Kitten tar.bz2; no network requests')
args = parser.parse_args()
repo = Path(__file__).resolve().parents[1]
manifest = json.loads((repo / 'app/src/main/assets/model-catalogue/kitten-nano-en.json').read_text())
files = {item['path']: item for item in manifest['files']}
assert len(files) == len(manifest['files'])
assert len(files) == 360
assert sum(item['bytes'] for item in files.values()) == 78_049_671
assert [voice['name'].removeprefix('Kitten ') for voice in manifest['voices']] == ['Jasper', 'Bella', 'Bruno', 'Luna', 'Hugo', 'Rosie', 'Leo', 'Kiki']
assert [voice['speaker'] for voice in manifest['voices']] == list(range(8))
if args.archive:
    archive = manifest['archive']
    assert args.archive.stat().st_size == archive['bytes']
    with args.archive.open('rb') as stream:
        assert hashlib.file_digest(stream, 'sha256').hexdigest() == archive['sha256']
    seen = set()
    with tarfile.open(args.archive, 'r:bz2') as source:
        for entry in source:
            if entry.isdir():
                continue
            assert entry.isfile() and entry.name.startswith(archive['root'] + '/')
            name = entry.name.removeprefix(archive['root'] + '/')
            assert name in files and name not in seen
            seen.add(name)
            expected = files[name]
            assert entry.size == expected['bytes']
            with source.extractfile(entry) as stream:
                assert hashlib.file_digest(stream, 'sha256').hexdigest() == expected['sha256'], name
    assert seen == files.keys()
print(f"Catalogue verified: {len(files)} files, 78,049,671 installed bytes, 8 named voices" + ('; archive and all file hashes match' if args.archive else ' (metadata only)'))
