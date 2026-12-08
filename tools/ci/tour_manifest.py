#!/usr/bin/env python3
"""Binds a JVM screen-tour picture set to the run that drew it, so a later check credits only those pictures.

scripts/run-selected-tests.sh runs it around a tour run (-Plubelink.screenTour=true):

  tour_manifest.py fingerprint                         prints the source fingerprint (before Gradle starts)
  tour_manifest.py write <folder> <fingerprint-file> <selector-or-property>...
                                                       after the run and its checks passed: refuses unless the source
                                                       is unchanged since the fingerprint was taken, then writes
                                                       <folder>/tour-manifest.json
  tour_manifest.py verify <folder>                     exits 0 only when the manifest is there, names this source
                                                       (the same commit and the same uncommitted changes) and lists
                                                       exactly the files under <folder>, each with its SHA-256

The source fingerprint is the HEAD commit plus every local change: each tracked file whose raw bytes differ from HEAD
(no clean or smudge filter, stat cache, file mark or display setting can hide one; only HEAD's bytes with every LF
written as CRLF, for a path Git writes with CRLF here (eol=crlf, core.autocrlf=true), count as unchanged; file modes are
not compared), each untracked file not ignored by HEAD's own .gitignore (an untracked folder or link by its contents), and
each file under app/src that HEAD's .gitignore ignores. Git runs in this tool's own checkout, whatever GIT_DIR and the
like say. A folder holding a symbolic link is neither
written nor verified. Pictures copied in, drawn by another renderer, left from another revision or
from before an edit, or changed after the run do not verify.
"""
import hashlib
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import time

MANIFEST = 'tour-manifest.json'
RENDERER = 'JVM screen tour (Robolectric), scripts/run-selected-tests.sh'


# Variables that point Git at another repository, work tree, index or set of settings than the checkout this tool
# belongs to: dropped, so the fingerprint always describes the tree being built.
_RELOCATING = ('GIT_DIR', 'GIT_WORK_TREE', 'GIT_INDEX_FILE', 'GIT_OBJECT_DIRECTORY', 'GIT_ALTERNATE_OBJECT_DIRECTORIES',
               'GIT_COMMON_DIR', 'GIT_NAMESPACE', 'GIT_CONFIG', 'GIT_CONFIG_PARAMETERS', 'GIT_CONFIG_COUNT')
_ENV = {k: v for k, v in os.environ.items()
        if k not in _RELOCATING and not k.startswith(('GIT_CONFIG_KEY_', 'GIT_CONFIG_VALUE_'))}
ROOT = pathlib.Path(__file__).resolve().parents[2]


def git(*args, stdin=None):
    """A Git command's output, run in this tool's own checkout; Git's own caches and display settings that could hide a
    change are switched off, and inherited variables that would point it elsewhere are dropped."""
    return subprocess.run(['git', '-c', 'core.fsmonitor=false', '-c', 'core.untrackedCache=false',
                           '-c', 'core.ignoreCase=false', '-c', 'core.quotePath=false', *args],
                          input=stdin, capture_output=True, check=True, cwd=ROOT, env=_ENV).stdout


def tree_digest(folder):
    """The names and bytes of everything under [folder]: an untracked nested repository or a linked folder counts by its
    contents, so an edit inside it changes the fingerprint. A link inside it is refused (its target's bytes would not
    be counted)."""
    digest = hashlib.sha256()
    def unreadable(e):
        raise SystemExit(f'no source fingerprint: could not read {e.filename}: {e.strerror}')
    for root, dirs, files in os.walk(folder, followlinks=False, onerror=unreadable):
        dirs.sort()
        for name in sorted(dirs + files):
            path = pathlib.Path(root) / name
            rel = str(path.relative_to(folder)).encode()
            if path.is_symlink():
                raise SystemExit(f'no source fingerprint: {path} is a link inside an untracked or linked folder, which '
                                 'this check does not follow')
            elif path.is_file():
                data = path.read_bytes()
                digest.update(b'F' + rel + b'\0' + str(len(data)).encode() + b'\0' + data)
            elif not path.is_dir():
                raise SystemExit(f'no source fingerprint: {path} is neither a file, a folder nor a link')
    return digest.hexdigest()


def content_id(path):
    """What a path that is not a tracked file holds: a file's bytes, a folder's contents (tree_digest), a link's target
    text with what it points to."""
    if path.is_symlink():
        target = path.resolve()
        inside = tree_digest(target) if target.is_dir() else (
            hashlib.sha256(target.read_bytes()).hexdigest() if target.is_file() else 'missing')
        return hashlib.sha256(f'{os.readlink(path)}\0{inside}'.encode()).hexdigest()
    if path.is_dir():
        return tree_digest(path)
    if path.is_file():
        return hashlib.sha256(path.read_bytes()).hexdigest()
    raise SystemExit(f'no source fingerprint: {path} is neither a file, a folder nor a link')


def line_endings_only(name, data, blob):
    """True when [data] is exactly [blob] with every LF written as CRLF, and Git writes CRLF for this path here: its
    effective attributes leave it text (not -text or binary) and say eol=crlf, or say no eol while core.autocrlf=true
    (as on Windows). An eol=lf or binary path is never accepted this way. A blob that already holds CR or NUL is never
    accepted either. Filters (clean, smudge, process) are never run, so none can make an edited file pass: an eol
    setting can explain line endings and nothing else."""
    if b'\r' in blob or b'\0' in blob or data != blob.replace(b'\n', b'\r\n'):
        return False
    attrs = {}
    for line in git('check-attr', 'text', 'eol', '--', name).decode().splitlines():
        _, attr, value = line.rsplit(': ', 2)
        attrs[attr] = value.strip()
    if attrs.get('text') == 'unset':
        return False
    if attrs.get('eol') != 'unspecified':
        return attrs.get('eol') == 'crlf'
    autocrlf = subprocess.run(['git', 'config', '--get', 'core.autocrlf'], capture_output=True, cwd=ROOT,
                              env=_ENV).stdout.decode().strip().lower()
    return autocrlf == 'true'


def blob_id(data):
    return hashlib.sha1(b'blob %d\0' % len(data) + data).hexdigest()


def local_changes():
    """Every way the working tree differs from HEAD, as sorted (kind, path, content id) entries, read from the files'
    raw bytes rather than through Git's view of them: no clean filter, stat cache, file mark (assume-unchanged,
    skip-worktree) or display setting can hide a change. A file counts as unchanged when its bytes are HEAD's blob or
    exactly what Git checks out for that blob here (line endings by .gitattributes or core.autocrlf). File modes are not compared. Files added
    to the index but not in HEAD count too. Untracked files are judged by HEAD's own .gitignore, not the working tree's (an added or edited ignore file cannot hide one).
    Raises SystemExit when something cannot be read or is a kind this check does not handle."""
    if git('rev-parse', '--show-object-format').strip() != b'sha1':
        raise SystemExit('no source fingerprint: only SHA-1 repositories are handled')
    top = pathlib.Path(git('rev-parse', '--show-toplevel').decode().strip())
    if top.resolve() != ROOT:
        raise SystemExit(f'no source fingerprint: Git\'s checkout is {top}, not this tool\'s ({ROOT})')
    entries = []
    for record in git('ls-tree', '-r', '-z', '--full-tree', 'HEAD').split(b'\0'):
        if not record:
            continue
        meta, name = record.split(b'\t', 1)
        mode, kind, obj = meta.split()
        path = top / name.decode()
        if mode not in (b'100644', b'100755'):
            raise SystemExit(f'no source fingerprint: {name.decode()} is a {kind.decode()} of mode {mode.decode()}, '
                             'which this check does not handle')
        if path.is_symlink():
            raise SystemExit(f'no source fingerprint: {name.decode()} is tracked as a file but is now a link, which this '
                             'check does not follow')
        if not path.is_file():
            entries.append(('deleted or replaced', name.decode(), ''))
        else:
            data = path.read_bytes()
            now = blob_id(data)
            # Bytes that differ from the blob may be its line endings written as CRLF by Git's checkout (an eol=crlf
            # attribute, core.autocrlf): only that exact difference is not a change.
            if now != obj.decode() and not line_endings_only(name.decode(), data,
                                                                   git('cat-file', 'blob', obj.decode())):
                entries.append(('modified', name.decode(), now))
    in_head = set(git('ls-tree', '-r', '-z', '--name-only', '--full-tree', 'HEAD').split(b'\0')) - {b''}
    for name in sorted(set(git('ls-files', '-z', '--full-name', ':/').split(b'\0')) - {b''} - in_head):
        path = top / name.decode()
        entries.append(('added to the index', name.decode(),
                        content_id(path) if path.is_symlink() or path.exists() else 'missing'))
    ignores = [n for n in git('ls-tree', '-r', '-z', '--name-only', '--full-tree', 'HEAD').split(b'\0')
               if n == b'.gitignore' or n.endswith(b'/.gitignore')]
    if ignores not in ([], [b'.gitignore']):
        raise SystemExit(f'no source fingerprint: HEAD has ignore files below the root ({ignores}), which this check '
                         'does not read')
    head_ignore = git('show', 'HEAD:.gitignore') if ignores else b''
    # Written and closed before Git reads it (an open temporary file cannot be read by another process on Windows).
    handle, rules = tempfile.mkstemp(suffix='.gitignore')
    try:
        with os.fdopen(handle, 'wb') as out:
            out.write(head_ignore)
        untracked = git('ls-files', '-o', '-z', '--full-name', f'--exclude-from={rules}', ':/').split(b'\0')
        # Files HEAD's own rules ignore under the app's source would still be built into it: they count too.
        ignored = git('ls-files', '-o', '-i', '-z', '--full-name', f'--exclude-from={rules}', '--', ':/app/src').split(b'\0')
    finally:
        os.unlink(rules)
    for name in sorted(n for n in untracked if n):
        path = top / name.decode()
        kind = 'untracked link' if path.is_symlink() else (
            'untracked folder (a nested repository?)' if path.is_dir() else 'untracked')
        entries.append((kind, name.decode(), content_id(path)))
    for name in sorted(n for n in ignored if n):
        path = top / name.decode()
        entries.append(('ignored under app/src', name.decode(), content_id(path)))
    return sorted(entries)


def fingerprint():
    """The commit and every local change (local_changes); the same working files give the same fingerprint whatever
    Git's settings show."""
    commit = git('rev-parse', 'HEAD').decode().strip()
    entries = local_changes()
    digest = hashlib.sha256(json.dumps(entries).encode()).hexdigest()
    return {'commit': commit, 'uncommitted_changes': bool(entries), 'source': digest if entries else 'clean'}


def links_under(folder):
    """Every symbolic link under the folder, the folder itself included (a linked directory's files would be read from
    elsewhere)."""
    if pathlib.Path(folder).is_symlink():
        return ['. (the folder itself)']
    found = []
    def unreadable(e):
        raise SystemExit(f'could not read {e.filename}: {e.strerror}')
    for root, dirs, files in os.walk(folder, followlinks=False, onerror=unreadable):
        found += [str((pathlib.Path(root) / n).relative_to(folder)) for n in dirs + files
                  if (pathlib.Path(root) / n).is_symlink()]
    return sorted(found)


def files_under(folder):
    return {str(p.relative_to(folder)): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(folder.rglob('*')) if p.is_file() and p.name != MANIFEST}


def write(folder, before_file, run):
    before = json.loads(pathlib.Path(before_file).read_text())
    now = fingerprint()
    if now != before:
        raise SystemExit(f'tour manifest not written: the source changed during the run ({before} -> {now})')
    links = links_under(folder)
    if links:
        raise SystemExit(f'tour manifest not written: links under {folder}: {links[:5]}')
    pictures = files_under(folder)
    if not pictures:
        raise SystemExit(f'tour manifest not written: no pictures under {folder}')
    (folder / MANIFEST).write_text(json.dumps({
        'renderer': RENDERER, **now, 'run': run, 'finished': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
        'files': pictures}, indent=1) + '\n')
    print(f'Tour manifest: {len(pictures)} files from {now["commit"][:12]}'
          + (' with uncommitted changes' if now['uncommitted_changes'] else ''))


def verify(folder):
    path = folder / MANIFEST
    if not path.is_file():
        return f'no {MANIFEST}: these pictures were not drawn by scripts/run-selected-tests.sh here'
    try:
        manifest = json.loads(path.read_text())
    except ValueError as e:
        return f'{MANIFEST} is not readable: {e}'
    if manifest.get('renderer') != RENDERER:
        return f'drawn by {manifest.get("renderer")!r}, not the JVM tour'
    if '-Plubelink.screenTour=true' not in manifest.get('run', []):
        return 'the run was not a screen tour (-Plubelink.screenTour=true)'
    links = links_under(folder)
    if links:
        return f'links under the folder, whose files are elsewhere: {links[:5]}'
    now = fingerprint()
    then = {k: manifest.get(k) for k in now}
    if then != now:
        return (f'drawn from {then["commit"]} ({then["source"]}), this source is {now["commit"]} ({now["source"]}):'
                ' run the tour again')
    listed, present = manifest.get('files', {}), files_under(folder)
    if listed != present:
        changed = sorted(n for n in listed.keys() & present.keys() if listed[n] != present[n])
        return (f'the files differ from the run\'s: added {sorted(present.keys() - listed.keys())[:5]}, '
                f'missing {sorted(listed.keys() - present.keys())[:5]}, changed {changed[:5]}')
    print(f'Tour manifest: {len(listed)} files drawn from {now["commit"][:12]}'
          + (' with uncommitted changes' if now['uncommitted_changes'] else '') + f', finished {manifest.get("finished")}')
    return None


if __name__ == '__main__':
    args = sys.argv[1:]
    if args == ['fingerprint']:
        print(json.dumps(fingerprint()))
    elif len(args) >= 3 and args[0] == 'write':
        write(pathlib.Path(args[1]), args[2], args[3:])
    elif len(args) == 2 and args[0] == 'verify':
        why = verify(pathlib.Path(args[1]))
        if why:
            print(f'Tour manifest mismatch: {why}')
            sys.exit(1)
    else:
        raise SystemExit(__doc__)
