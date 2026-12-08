#!/usr/bin/env python3
"""Fails unless every named Gradle task ran in the build whose plain console log is given.

Usage: gradle_ran.py <log> <task path>...      e.g. gradle_ran.py build.log :app:compileDebugKotlin :app:packageDebug

Gradle with --console=plain writes one line per task it handled: "> Task :app:x" when the task ran, or the same line
followed by an outcome when it did not (UP-TO-DATE, FROM-CACHE, NO-SOURCE, SKIPPED). A task that ran but failed is
also "> Task :app:x FAILED"; Gradle's own exit status reports that, and this check fails on it too. A gate passes only
when its task ran in that run, so each named task must have the bare line (repeated when its output was flushed in
parts) and no line with an outcome. A
log that cannot be read, or holds no task lines at all (the console was not plain), fails. Prints one line per task.
"""
import re
import sys

TASK = re.compile(r'^> Task (\S+)(?: (.+))?$')


def outcomes(text):
    """{task path: [outcome or '' for ran]} for every task line in the log."""
    found = {}
    for line in text.splitlines():
        m = TASK.match(line.rstrip('\r'))
        if m:
            found.setdefault(m.group(1), []).append(m.group(2) or '')
    return found


def problems(text, tasks):
    seen = outcomes(text)
    if not seen:
        return ['no "> Task" lines in the log: was Gradle run with --console=plain?']
    found = []
    for task in tasks:
        states = seen.get(task)
        if not states:
            found.append(f'{task} is not in the log: it did not run')
        elif any(states):   # any labelled outcome; a bare line repeated (output flushed in parts) still ran
            found.append(f'{task} did not run: {", ".join(s or "ran" for s in states)}')
    return found


def main(argv):
    if len(argv) < 2 or not all(t.startswith(':') for t in argv[1:]):
        raise SystemExit(__doc__)
    try:
        with open(argv[0], encoding='utf-8', errors='replace') as f:
            text = f.read()
    except OSError as e:
        print(f'FAIL: could not read the Gradle log {argv[0]}: {e.strerror}')
        return 1
    found = problems(text, argv[1:])
    if outcomes(text):   # with no task lines at all, no task is shown as ran
        for task in argv[1:]:
            if not any(p.startswith(task + ' ') for p in found):
                print(f'ran: {task}')
    for p in found:
        print(f'FAIL: {p}')
    return 1 if found else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
