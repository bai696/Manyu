"""Check or import optional files from a local V8.2 tree. Never fetch remote files."""
from pathlib import Path
import argparse
import hashlib
import json
import shutil

ROOT = Path(__file__).resolve().parents[1]
FILES = json.loads((ROOT / 'tools/resources.json').read_text(encoding='utf-8'))


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('source', type=Path, help='Local asset directory with project-relative paths')
    cli.add_argument('--apply', action='store_true', help='Copy verified missing files')
    args = cli.parse_args()
    base = args.source.resolve(strict=True)
    todo = []
    for name, wanted in FILES.items():
        src = (base / name).resolve()
        dest = (ROOT / name).resolve()
        if not src.is_relative_to(base) or not dest.is_relative_to(ROOT):
            raise SystemExit('Invalid resource path')
        if not src.is_file() or sha(src) != wanted:
            raise SystemExit('Missing or unexpected file: ' + name)
        if dest.exists():
            if sha(dest) != wanted:
                raise SystemExit('Refusing to replace ' + name)
        else:
            todo.append((src, dest))
    print('Verified', len(FILES), 'resources. Missing locally:', len(todo))
    if args.apply:
        for src, dest in todo:
            dest.parent.mkdir(parents=True, exist_ok=True)
            with src.open('rb') as reader, dest.open('xb') as writer:
                shutil.copyfileobj(reader, writer)
        print('Imported', len(todo))


if __name__ == '__main__':
    main()
