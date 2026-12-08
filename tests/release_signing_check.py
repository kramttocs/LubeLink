#!/usr/bin/env python3
"""The signed release is built only from the commit being released, and its secrets are read in a stated order (OD-64).
Runs scripts/build-signed-release.sh in a throwaway Git repository with synthetic inputs; no key, no build, no network.
- Source: the checked-out commit must be the commit named (the tag's in CI), with no local changes; a different
  commit, a branch whose tip differs, a name that is not a commit, a changed file and an added file each stop it
  before any secret is read.
- Secrets, every one of the 16 present/absent combinations: without the encoded key, a notice and exit 0 whatever the
  other three hold; with it, exit 1 naming the first missing one; with all four (a key that is not a key), exit 1
  because it cannot be read. Nothing is written to the output folder and no key folder is left behind.
- The workflow's own steps, run in order by a small stand-in for the runner (not GitHub Actions itself): the build
  job's checkout and revision step, then every step of the release job, against a repository whose tag carries this
  script and whose older revision carries a signing script with the old interface (it ignores the commit argument and
  would sign). Started on the tag with no revision, with the tag's commit, or with a branch that moves after the build
  job resolved it, the release reaches this script on the tag's commit. Started with the older commit or a branch at
  it, the job stops at its first step, before checkout: the older script never runs and sees no secret. The same
  older revision does reach its script when that first step is left out, so the check tells the two apart.
- The workflow (text): one job resolves the revision to a commit, every other job checks out that commit, and the
  release job's first step compares it with the tag's commit before checkout.
Run from anywhere; exits non-zero with every failure listed."""
import itertools, os, re, shutil, subprocess, sys, tempfile
from pathlib import Path

root = Path(__file__).resolve().parent.parent
SCRIPT = root / 'scripts/build-signed-release.sh'
SECRETS = ['LUBELINK_RELEASE_KEYSTORE_B64', 'LUBELINK_RELEASE_STORE_PASSWORD', 'LUBELINK_RELEASE_KEY_ALIAS',
           'LUBELINK_RELEASE_KEY_PASSWORD']
failures, passed = [], 0

def check(name, ok, detail=''):
    global passed
    if ok: passed += 1
    else: failures.append(f'{name}: {detail}')

def git(repo, *args):
    return subprocess.run(['git', '-C', str(repo), *args], check=True, capture_output=True, text=True).stdout.strip()

work = Path(tempfile.mkdtemp(prefix='release-signing-check.'))
try:
    repo = work / 'repo'
    (repo / 'scripts').mkdir(parents=True)
    shutil.copy2(SCRIPT, repo / 'scripts/build-signed-release.sh')
    (repo / 'app.txt').write_text('synthetic source 1\n')
    # As in this project: a file Git checks out with CRLF (gradlew.bat, by .gitattributes), so its bytes on disk are
    # never the blob's.
    (repo / '.gitattributes').write_text('*.bat text eol=crlf\n')
    (repo / 'tool.bat').write_text('@echo off\nrem synthetic\n')
    # A HEAD .gitignore with a pattern a file under the app's source could match (the review of the v2.6 changes).
    (repo / '.gitignore').write_text('*.key\n')
    env0 = {k: v for k, v in os.environ.items() if k not in SECRETS and not k.startswith('GIT_')}
    env0.update(GIT_AUTHOR_NAME='Synthetic', GIT_AUTHOR_EMAIL='synthetic@example.invalid',
                GIT_COMMITTER_NAME='Synthetic', GIT_COMMITTER_EMAIL='synthetic@example.invalid')
    subprocess.run(['git', 'init', '-q', '-b', 'main', str(repo)], check=True, env=env0)
    git(repo, 'add', '-A'); subprocess.run(['git', '-C', str(repo), 'commit', '-qm', 'one'], check=True, env=env0)
    tagged = git(repo, 'rev-parse', 'HEAD')
    (repo / 'tool.bat').unlink(); git(repo, 'checkout', '-q', '--', 'tool.bat')
    if b'\r\n' not in (repo / 'tool.bat').read_bytes():
        failures.append('set-up: tool.bat was not checked out with CRLF')
    (repo / 'app.txt').write_text('synthetic source 2\n')
    subprocess.run(['git', '-C', str(repo), 'commit', '-qam', 'two'], check=True, env=env0)
    other = git(repo, 'rev-parse', 'HEAD')
    git(repo, 'branch', 'moved', other)
    git(repo, 'checkout', '-q', tagged)
    # An SDK folder with no tools, so a run that got past the secrets would stop at the key, never at a build.
    sdk = work / 'sdk/build-tools/36.0.0'; sdk.mkdir(parents=True)
    temp = work / 'temp'; temp.mkdir()
    out = work / 'out'

    def run(commit, secrets=(), extra_env=None):
        env = dict(env0, ANDROID_HOME=str(work / 'sdk'), RUNNER_TEMP=str(temp), **(extra_env or {}))
        env.update({k: 'synthetic-value' for k in secrets})
        if SECRETS[0] in secrets: env[SECRETS[0]] = 'bm90IGEga2V5'  # base64 of "not a key"
        r = subprocess.run(['bash', str(repo / 'scripts/build-signed-release.sh'), str(out), *([commit] if commit else [])],
                           env=env, capture_output=True, text=True, timeout=60)
        return r.returncode, r.stdout + r.stderr

    def clean(name):
        check(f'{name}: nothing written', not out.exists(), 'the output folder exists')
        check(f'{name}: no key folder left', not any(temp.iterdir()), f'left {sorted(p.name for p in temp.iterdir())}')

    # Source: stopped before any secret is read, so all four are present here.
    for name, commit, expect in [('the tag commit', tagged, None),
                                 ('a different commit', other, 'not the commit to release'),
                                 ('a branch whose tip differs', 'moved', 'not the commit to release'),
                                 ('a name that is not a commit', 'no-such-revision', 'not the commit to release'),
                                 ('no commit named', None, 'usage')]:
        code, text = run(commit, SECRETS)
        if expect is None:
            check(f'source {name}', code == 1 and 'could not be read' in text, f'exit {code}: {text.strip()}')
        else:
            check(f'source {name}', code != 0 and expect in text and 'could not be read' not in text,
                  f'exit {code}: {text.strip()}')
        clean(f'source {name}')
    (repo / 'app.txt').write_text('changed after the commit\n')
    code, text = run(tagged, SECRETS)
    check('source with a changed file', code == 1 and 'local changes' in text, f'exit {code}: {text.strip()}')
    git(repo, 'checkout', '-q', '--', 'app.txt')
    (repo / 'added.txt').write_text('not committed\n')
    code, text = run(tagged, SECRETS)
    check('source with an added file', code == 1 and 'local changes' in text, f'exit {code}: {text.strip()}')
    (repo / 'added.txt').unlink()
    # Git settings that change what `git status` shows must not hide a change from the guard.
    hidden = [
        ('an added file with untracked files hidden from status', lambda: git(repo, 'config', 'status.showUntrackedFiles', 'no'),
         lambda: (repo / 'added.txt').write_text('not committed\n'), 'local changes'),
        ('an added file ignored only by .git/info/exclude', lambda: ((repo / '.git/info').mkdir(exist_ok=True),
         (repo / '.git/info/exclude').write_text('added.txt\n')), lambda: (repo / 'added.txt').write_text('x\n'), 'local changes'),
        ('an added file ignored only by a personal excludes file', lambda: ((work / 'personal-ignore').write_text('added.txt\n'),
         git(repo, 'config', 'core.excludesFile', str(work / 'personal-ignore'))),
         lambda: (repo / 'added.txt').write_text('x\n'), 'local changes'),
        ('a changed file marked assume-unchanged', lambda: git(repo, 'update-index', '--assume-unchanged', 'app.txt'),
         lambda: (repo / 'app.txt').write_text('changed after the commit\n'), 'local changes'),
        ('a changed file marked skip-worktree', lambda: git(repo, 'update-index', '--skip-worktree', 'app.txt'),
         lambda: (repo / 'app.txt').write_text('changed after the commit\n'), 'local changes'),
        # The review of the first fix: changes git diff does not show.
        ('a file turned to CRLF under text=auto', lambda: (repo / '.git/info').mkdir(exist_ok=True) or
         (repo / '.git/info/attributes').write_text('* text=auto\n'),
         lambda: (repo / 'app.txt').write_bytes(b'synthetic source 1\r\n'), 'local changes'),
        # Bytes that are exactly Git's checkout form here are not a change (core.autocrlf on Windows, eol attributes).
        ('a file in CRLF under core.autocrlf=true, as Git checks it out there', lambda: git(repo, 'config', 'core.autocrlf', 'true'),
         lambda: (repo / 'app.txt').write_bytes(b'synthetic source 1\r\n'), 'could not be read'),
        ('a file in CRLF under an eol=crlf attribute, as Git checks it out', lambda: ((repo / '.git/info').mkdir(exist_ok=True),
         (repo / '.git/info/attributes').write_text('*.txt text eol=crlf\n')),
         lambda: (repo / 'app.txt').write_bytes(b'synthetic source 1\r\n'), 'could not be read'),
        # core.autocrlf never overrides a path's own attributes: an eol=lf or binary path is checked out unchanged.
        ('a file in CRLF under core.autocrlf=true whose attribute says eol=lf', lambda: (git(repo, 'config', 'core.autocrlf', 'true'),
         (repo / '.git/info').mkdir(exist_ok=True), (repo / '.git/info/attributes').write_text('*.txt text eol=lf\n')),
         lambda: (repo / 'app.txt').write_bytes(b'synthetic source 1\r\n'), 'local changes'),
        ('a file in CRLF under core.autocrlf=true marked binary', lambda: (git(repo, 'config', 'core.autocrlf', 'true'),
         (repo / '.git/info').mkdir(exist_ok=True), (repo / '.git/info/attributes').write_text('*.txt binary\n')),
         lambda: (repo / 'app.txt').write_bytes(b'synthetic source 1\r\n'), 'local changes'),
        ('a line a clean filter removes', lambda: ((repo / '.git/info').mkdir(exist_ok=True),
         (repo / '.git/info/attributes').write_text('*.txt filter=hide\n'),
         git(repo, 'config', 'filter.hide.clean', "sed '/INJECTED/d'")),
         lambda: (repo / 'app.txt').write_text('synthetic source 1\nINJECTED\n'), 'local changes'),
        # The review of the v2.6 changes: a smudge filter in local settings made Git's "checkout form" the edited file
        # itself, so any edit passed; only a pure line-ending difference from the commit is not a change.
        ('an edit hidden by a smudge filter that outputs the file as it is', lambda: ((repo / '.git/info').mkdir(exist_ok=True),
         (repo / '.git/info/attributes').write_text('*.txt filter=hide\n'),
         git(repo, 'config', 'filter.hide.smudge', 'cat %f')),
         lambda: (repo / 'app.txt').write_text('changed after the commit\n'), 'local changes'),
        ('a file under the app source that HEAD\'s .gitignore ignores (it would be packaged)', lambda: None,
         lambda: ((repo / 'app/src/main/res/raw').mkdir(parents=True), (repo / 'app/src/main/res/raw/extra.key').write_text('x\n')),
         'local changes'),
        ('a tracked file replaced by a folder', lambda: None,
         lambda: ((repo / 'app.txt').unlink(), (repo / 'app.txt').mkdir()), 'deleted or replaced'),
        ('an edit of the same size and time with core.checkStat=minimal',
         lambda: git(repo, 'config', 'core.checkStat', 'minimal'),
         lambda: (lambda st: ((repo / 'app.txt').write_text('synthetic source X\n'),
                              os.utime(repo / 'app.txt', ns=(st.st_atime_ns, st.st_mtime_ns))))((repo / 'app.txt').stat()),
         'local changes'),
        ('an edit hidden by an fsmonitor hook that reports nothing',
         lambda: ((work / 'quiet-hook').write_text('#!/bin/sh\nprintf "\\0"\n'), (work / 'quiet-hook').chmod(0o755),
                  git(repo, 'config', 'core.fsmonitor', str(work / 'quiet-hook')), git(repo, 'status', '--porcelain')),
         lambda: (repo / 'app.txt').write_text('changed after the commit\n'), 'local changes'),
        ('a new file whose name differs only in case, with core.ignoreCase', lambda: git(repo, 'config', 'core.ignoreCase', 'true'),
         lambda: (repo / 'APP.txt').write_text('another file\n'), 'local changes'),
        ('an added file hidden by a .gitignore changed to ignore everything', lambda: None,
         lambda: ((repo / '.gitignore').write_text('*\n'), (repo / 'added.txt').write_text('x\n')), 'local changes'),
        ('an untracked nested repository', lambda: None,
         lambda: subprocess.run(['git', 'init', '-q', str(repo / 'nested')], check=True), 'local changes'),
        ('a deleted file', lambda: None, lambda: (repo / 'app.txt').unlink(), 'local changes'),
        ('a new file added to the index', lambda: None,
         lambda: ((repo / 'added.txt').write_text('staged\n'), git(repo, 'add', 'added.txt')), 'local changes'),
        ('a new file marked intent-to-add', lambda: None,
         lambda: ((repo / 'added.txt').write_text('intent\n'), git(repo, 'add', '-N', 'added.txt')), 'local changes'),
    ]
    for name, configure, change, expect in hidden:
        configure()
        change()
        code, text = run(tagged, SECRETS)
        check(f'source with {name}', code == 1 and expect in text, f'exit {code}: {text.strip()}')
        # Undo: settings, marks and files, then the tag commit is clean again.
        for key in ('status.showUntrackedFiles', 'core.excludesFile', 'core.autocrlf', 'filter.hide.clean', 'filter.hide.smudge',
                    'core.checkStat', 'core.fsmonitor', 'core.ignoreCase'):
            subprocess.run(['git', '-C', str(repo), 'config', '--unset', key], capture_output=True)
        git(repo, 'reset', '-q')
        git(repo, 'update-index', '--no-assume-unchanged', 'app.txt')   # one flag per call: given both, Git keeps a mark
        git(repo, 'update-index', '--no-skip-worktree', 'app.txt')
        (repo / '.git/info/exclude').unlink(missing_ok=True)
        (repo / '.git/info/attributes').unlink(missing_ok=True)
        for extra in ('added.txt', 'APP.txt', '.gitignore'):
            (repo / extra).unlink(missing_ok=True)
        shutil.rmtree(repo / 'nested', ignore_errors=True)
        shutil.rmtree(repo / 'app', ignore_errors=True)
        if (repo / 'app.txt').is_dir(): (repo / 'app.txt').rmdir()
        git(repo, 'checkout', '-q', '--', 'app.txt', '.gitignore')
    # Git's location variables inherited from the caller (GIT_DIR, GIT_WORK_TREE) point at a clean copy while the
    # checkout the script builds is edited: the guard must judge the checkout it builds.
    clone = work / 'clean-copy'
    subprocess.run(['git', 'clone', '-q', str(repo), str(clone)], check=True, env=env0)
    git(clone, 'checkout', '-q', tagged)
    (repo / 'app.txt').write_text('changed after the commit\n')
    code, text = run(tagged, SECRETS, {'GIT_DIR': str(clone / '.git'), 'GIT_WORK_TREE': str(clone)})
    check('source edited while GIT_DIR and GIT_WORK_TREE name a clean copy', code == 1 and 'local changes' in text,
          f'exit {code}: {text.strip()}')
    git(repo, 'checkout', '-q', '--', 'app.txt')
    shutil.rmtree(clone)
    # A large index (over 64 KiB of `git ls-files -v`) with a marked, changed file sorting first: a guard that reads
    # the list through a pipe that can stop early must still see it.
    big = work / 'big'
    (big / 'scripts').mkdir(parents=True)
    shutil.copy2(SCRIPT, big / 'scripts/build-signed-release.sh')
    for i in range(3000):
        (big / f'f{i:05d}.txt').write_text(f'synthetic {i}\n')
    (big / 'a-first.txt').write_text('synthetic first\n')
    subprocess.run(['git', 'init', '-q', '-b', 'main', str(big)], check=True, env=env0)
    git(big, 'add', '-A'); subprocess.run(['git', '-C', str(big), 'commit', '-qm', 'big'], check=True, env=env0)
    git(big, 'update-index', '--assume-unchanged', 'a-first.txt')
    (big / 'a-first.txt').write_text('changed under the mark\n')
    env = dict(env0, ANDROID_HOME=str(work / 'sdk'), RUNNER_TEMP=str(temp), **{k: 'synthetic-value' for k in SECRETS})
    env[SECRETS[0]] = 'bm90IGEga2V5'
    results = [subprocess.run(['bash', str(big / 'scripts/build-signed-release.sh'), str(out), git(big, 'rev-parse', 'HEAD')],
                              env=env, capture_output=True, text=True, timeout=120) for _ in range(5)]
    check('source in a large repository with a marked, changed file sorting first (5 runs)',
          all(r.returncode == 1 and 'local changes' in r.stdout + r.stderr for r in results),
          '; '.join(f'exit {r.returncode}: {(r.stdout + r.stderr).strip()[:120]}' for r in results))
    shutil.rmtree(big)
    # A clean checkout where Git keeps core.fileMode=false and the executable bits are missing (Git for Windows, WSL on
    # /mnt/c): only modes differ, which no build reads, so the guard lets it through.
    git(repo, 'config', 'core.fileMode', 'false')
    script = repo / 'scripts/build-signed-release.sh'
    script.chmod(0o644)
    code, text = run(tagged, SECRETS)
    check('source with only file modes changed (core.fileMode=false)', code == 1 and 'could not be read' in text,
          f'exit {code}: {text.strip()}')
    script.chmod(0o755)
    subprocess.run(['git', '-C', str(repo), 'config', '--unset', 'core.fileMode'], capture_output=True)
    code, text = run(tagged, SECRETS)
    check('source clean again after the hidden-change cases', code == 1 and 'could not be read' in text,
          f'exit {code}: {text.strip()}')
    clean('source with local changes')

    # Secrets: all 16 combinations, on the tag commit.
    for present in itertools.chain.from_iterable(itertools.combinations(SECRETS, n) for n in range(5)):
        name = 'secrets ' + ('+'.join(s.removeprefix('LUBELINK_RELEASE_') for s in present) or 'none')
        code, text = run(tagged, present)
        if SECRETS[0] not in present:
            check(name, code == 0 and 'No release signing key secret' in text, f'exit {code}: {text.strip()}')
        elif len(present) < 4:
            first_missing = next(s for s in SECRETS if s not in present)
            check(name, code == 1 and f'{first_missing} is missing' in text, f'exit {code}: {text.strip()}')
        else:
            check(name, code == 1 and 'could not be read' in text, f'exit {code}: {text.strip()}')
        clean(name)
finally:
    shutil.rmtree(work, ignore_errors=True)

workflow = (root / '.github/workflows/android-ci.yml').read_text(encoding='utf-8')
jobs = dict(re.findall(r'(?ms)^  ([a-z-]+):\n(.*?)(?=^  [a-z-]+:\n|\Z)', workflow.split('\njobs:\n', 1)[1]))

def steps_of(job_text):
    """The job's steps as dicts (uses, name, id, if, ref, env, run), read from this workflow's own layout."""
    body = job_text.split('\n    steps:\n', 1)[1]
    out = []
    for block in re.split(r'(?m)^      - ', body)[1:]:
        lines = ('        ' + block).splitlines()  # the step's first line, after '      - ', as its other keys
        step, i = {'env': {}}, 0
        while i < len(lines):
            m = re.match(r'^        (uses|name|id|if|run): ?(.*)$', lines[i])
            if m and m.group(1) == 'run' and m.group(2) == '|':
                i += 1; run = []
                while i < len(lines) and (lines[i].startswith('          ') or not lines[i].strip()):
                    run.append(lines[i][10:]); i += 1
                step['run'] = '\n'.join(run) + '\n'; continue
            if m: step[m.group(1)] = m.group(2)
            elif lines[i] == '        env:':
                i += 1
                while i < len(lines) and lines[i].startswith('          '):
                    k, v = lines[i].strip().split(': ', 1); step['env'][k] = v; i += 1
                continue
            elif re.match(r'^          ref: ', lines[i]): step['ref'] = lines[i].split(': ', 1)[1]
            i += 1
        out.append(step)
    return out

def expand(text, values):
    def one(m):
        if m.group(1) not in values: raise KeyError(f'expression not modelled: {m.group(1)}')
        return values[m.group(1)]
    return re.sub(r'\$\{\{\s*([^}]+?)\s*\}\}', one, text)

def run_steps(steps, values, origin, workspace, env_extra):
    """Runs steps as the runner would: a checkout clones the origin at its ref, other actions are skipped, and a
    run step runs in bash -eo pipefail with its env. Stops at the first failing step. Returns (ok, log, outputs)."""
    workspace.mkdir(parents=True); log, outputs = [], {}
    out_file, env_file = workspace.parent / (workspace.name + '.out'), workspace.parent / (workspace.name + '.env')
    for step in steps:
        if 'if' in step and 'run' in step: raise KeyError(f'a run step with a condition is not modelled: {step}')
        uses = step.get('uses', '')
        if uses.startswith('actions/checkout@'):
            ref = expand(step.get('ref', ''), values) or values['github.sha']
            subprocess.run(['git', 'clone', '-q', str(origin), str(workspace / 'src')], check=True)
            subprocess.run(['git', '-C', str(workspace / 'src'), 'checkout', '-q', ref], check=True)
            log.append(f'checkout {ref}'); continue
        if 'run' not in step: continue
        env = dict(env0, GITHUB_OUTPUT=str(out_file), GITHUB_ENV=str(env_file), **env_extra)
        env.update({k: expand(v, values) for k, v in step['env'].items()})
        cwd = workspace / 'src' if (workspace / 'src').exists() else workspace
        r = subprocess.run(['bash', '--noprofile', '--norc', '-eo', 'pipefail', '-c', expand(step['run'], values)],
                           cwd=cwd, env=env, capture_output=True, text=True, timeout=60)
        log.append(f"{step.get('name', 'run')}: exit {r.returncode} {(r.stdout + r.stderr).strip()}")
        if out_file.exists():
            outputs.update(l.split('=', 1) for l in out_file.read_text().splitlines() if '=' in l)
        if r.returncode != 0: return False, log, outputs
    return True, log, outputs

# A repository like the project's: an older revision whose signing script has the old interface (ignores the commit
# argument, would sign with whatever secrets it is given), the tag on a revision with this script, and a later one.
OLD_SCRIPT = '''#!/usr/bin/env bash
echo "older script ran: $*"; [ -n "${LUBELINK_RELEASE_KEYSTORE_B64:-}" ] && echo "older script saw the key"
touch "$SIGN_MARKER"; exit 0
'''
work = Path(tempfile.mkdtemp(prefix='release-workflow-check.'))
try:
    origin = work / 'origin'; (origin / 'scripts').mkdir(parents=True)
    subprocess.run(['git', 'init', '-q', '-b', 'main', str(origin)], check=True, env=env0)
    def commit(script_text, message):
        (origin / 'scripts/build-signed-release.sh').write_text(script_text); (origin / 'scripts/build-signed-release.sh').chmod(0o755)
        (origin / 'note.txt').write_text(message + '\n')
        git(origin, 'add', '-A'); subprocess.run(['git', '-C', str(origin), 'commit', '-qm', message], check=True, env=env0)
        return git(origin, 'rev-parse', 'HEAD')
    older = commit(OLD_SCRIPT, 'older')
    tag = commit(SCRIPT.read_text(), 'tagged')
    later = commit(OLD_SCRIPT, 'later')
    git(origin, 'tag', 'release-tag', tag); git(origin, 'branch', 'old', older); git(origin, 'branch', 'moving', tag)
    build_steps = steps_of(jobs['build-and-unit'])
    build_steps = build_steps[:next(i for i, st in enumerate(build_steps) if st.get('id') == 'revision') + 1]
    release_steps = steps_of(jobs['release'])
    secrets = {f'secrets.{k}': 'synthetic-value' for k in SECRETS}

    def tag_run(name, revision, move_branch=False, steps=None, with_secrets=True):
        marker = work / f'{name}.signed'
        values = {'inputs.revision': revision, 'github.sha': tag}
        ok, blog, out = run_steps(build_steps, values, origin, work / f'{name}-build', {})
        if move_branch: git(origin, 'branch', '-f', 'moving', later)
        values.update({'needs.build-and-unit.outputs.commit': out.get('commit', '')},
                      **(secrets if with_secrets else {f'secrets.{k}': '' for k in SECRETS}))
        ok, rlog, _ = run_steps(steps or release_steps, values, origin, work / f'{name}-release',
                                {'SIGN_MARKER': str(marker), 'ANDROID_HOME': str(work / 'no-sdk')})
        if move_branch: git(origin, 'branch', '-f', 'moving', tag)
        return ok, out.get('commit'), '\n'.join(rlog), marker.exists()

    for name, revision, move in [('no revision', '', False), ('the tag commit', tag, False),
                                 ('a branch that moves after the build job', 'moving', True)]:
        ok, resolved, log, signed_old = tag_run(name.replace(' ', '-'), revision, move, with_secrets=False)
        check(f'workflow run, {name}: the build job resolves the tag commit', resolved == tag, f'resolved {resolved}')
        check(f'workflow run, {name}: this script runs on the tag commit',
              ok and f'checkout {tag}' in log and 'No release signing key secret' in log, log)
        check(f'workflow run, {name}: the later revision never runs', not signed_old, log)
    for name, revision in [('the older commit', older), ('a branch at the older commit', 'old')]:
        ok, resolved, log, signed_old = tag_run(name.replace(' ', '-'), revision)
        check(f'workflow run, {name}: the job stops at its first step', not ok and 'nothing is signed' in log
              and 'checkout' not in log, log)
        check(f'workflow run, {name}: the older script never runs or sees the key',
              not signed_old and 'older script' not in log, log)
    ok, _, log, signed_old = tag_run('without-the-first-step', older, steps=release_steps[1:])
    check('workflow run, the older commit without the first step: its script runs (the check tells them apart)',
          signed_old and 'older script saw the key' in log, log)
finally:
    shutil.rmtree(work, ignore_errors=True)

# The workflow (text): the build job resolves the commit; every other checkout uses it; the release's first step
# compares it with the tag's commit; the script is given the tag's commit too.
build = jobs.get('build-and-unit', '')
check('workflow: the build job resolves the commit',
      'commit: ${{ steps.revision.outputs.commit }}' in build and 'id: revision' in build
      and 'echo "commit=$(git rev-parse HEAD)" >> "$GITHUB_OUTPUT"' in build, 'no commit output')
for job, text in jobs.items():
    refs = re.findall(r'uses: actions/checkout@\S+\n\s+with:\n(?:\s+\S.*\n)*?\s+ref: (.*)', text)
    want = '${{ inputs.revision }}' if job == 'build-and-unit' else '${{ needs.build-and-unit.outputs.commit }}'
    check(f'workflow: {job} checks out the resolved commit', refs == [want], f'checkout refs {refs}')
    if job != 'build-and-unit':
        check(f'workflow: {job} waits for the build job',
              re.search(r'(?m)^    needs: (build-and-unit|\[build-and-unit(, [a-z-]+)*\])$', text) is not None,
              'no needs: build-and-unit')
release = jobs.get('release', '')
first = steps_of(release)[0] if release else {}
check('workflow: the release job first compares the tested commit with the tag commit, before checkout',
      first.get('env') == {'RESOLVED_COMMIT': '${{ needs.build-and-unit.outputs.commit }}', 'TAG_COMMIT': '${{ github.sha }}'}
      and '[ "$RESOLVED_COMMIT" != "$TAG_COMMIT" ]' in first.get('run', '') and 'exit 1' in first.get('run', ''),
      f'first step {first}')
check('workflow: the release passes the tag commit',
      'TAG_COMMIT: ${{ github.sha }}' in release and './scripts/build-signed-release.sh release-out "$TAG_COMMIT"' in release,
      'the script is not given the tag commit')

# The release signs only when every test job passed (LL-03): it needs all of them, and its condition, evaluated for
# every combination of their results on a tag, is true only when all three succeeded.
GATES = ['build-and-unit', 'harness-and-real-server', 'instrumented']
needs_line = re.search(r'(?m)^    needs: (.*)$', release)
needs = [n.strip() for n in needs_line.group(1).strip('[]').split(',')] if needs_line else []
check('workflow: the release needs every test job', sorted(needs) == sorted(GATES), f'needs {needs}')
cond = re.search(r'(?m)^    if: \$\{\{ (.*) \}\}$', release)
def release_runs(results, ref='refs/tags/v1'):
    expr = cond.group(1)
    expr = expr.replace('!cancelled()', 'True').replace("startsWith(github.ref, 'refs/tags/')", repr(ref.startswith('refs/tags/')))
    expr = re.sub(r'needs\.([a-z-]+)\.result', lambda m: repr(results[m.group(1)]), expr)
    if re.search(r'[a-z-]+\.|\(', expr.replace('True', '').replace('False', '')):
        raise KeyError(f'release condition not modelled: {cond.group(1)}')
    return eval(expr.replace('&&', ' and ').replace('||', ' or ').replace('!', ' not '), {})
if cond:
    import itertools
    for combo in itertools.product(['success', 'failure', 'skipped', 'cancelled'], repeat=3):
        results = dict(zip(GATES, combo))
        try: runs = release_runs(results)
        except (KeyError, SyntaxError, NameError) as e: check('workflow: the release condition can be evaluated', False, str(e)); break
        check(f'workflow: release with {results}', runs == all(r == 'success' for r in combo),
              f'signs={runs}')
    check('workflow: no release on a branch', not release_runs(dict.fromkeys(GATES, 'success'), 'refs/heads/main'), 'signs on a branch')
else:
    check('workflow: the release has a condition', False, 'no if: ${{ ... }} line')

if failures:
    print('\n'.join(f'FAIL {f}' for f in failures))
    print(f'Release signing check: {len(failures)} failed, {passed} passed')
    sys.exit(1)
print(f'Passed release signing check: {passed} checks (source, all 16 secret combinations, the workflow run, workflow text)')
