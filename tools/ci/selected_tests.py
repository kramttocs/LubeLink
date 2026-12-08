#!/usr/bin/env python3
"""Checks that every requested test selection executed.

Usage: selected_tests.py <results-dir> --since <epoch-seconds> <selector>...

<results-dir> holds Gradle's JUnit XML (TEST-*.xml). Each <selector> is one value given to Gradle's --tests: a class
or class.method, fully qualified or (starting with a capital letter) by simple name, with '*' matching any text.
Exits 0 only when:
  - every result file was written at or after --since (a stale file from an earlier run is not this run's evidence),
  - no case failed or errored,
  - every selector matches at least one case, and no case it matches was skipped (a skipped case did not execute).
Prints one line per selector with how many cases it matched and how many passed. scripts/run-selected-tests.sh starts
from an empty results folder, runs Gradle with the selectors and then this check. tools/ci/junit_counts.py counts a
whole folder and cannot see a selection.
"""
import pathlib
import re
import sys
import xml.etree.ElementTree as ET


def selector_regex(selector):
    return re.compile('.*'.join(re.escape(part) for part in selector.split('*')) + r'\Z')


def candidates(classname, name, selector):
    """The names Gradle's filter compares a case with: class and class.method, with and without parameters."""
    bare = re.sub(r'\[.*\]\Z', '', name)
    simple = classname.rsplit('.', 1)[-1]
    names = [classname, f'{classname}.{name}', f'{classname}.{bare}']
    if selector[:1].isupper():
        names += [simple, f'{simple}.{name}', f'{simple}.{bare}']
    return names


def read_cases(folder, since):
    files = sorted(pathlib.Path(folder).glob('TEST-*.xml')) if pathlib.Path(folder).is_dir() else []
    if not files:
        raise SystemExit(f'FAIL: no JUnit result files in {folder}: nothing executed')
    stale = [f.name for f in files if f.stat().st_mtime < since]
    if stale:
        raise SystemExit(f'FAIL: result files older than this run (not its evidence): {stale}')
    cases = []
    for f in files:
        root = ET.parse(f).getroot()
        for case in root.iter('testcase'):
            state = ('failed' if case.find('failure') is not None or case.find('error') is not None
                     else 'skipped' if case.find('skipped') is not None else 'passed')
            cases.append((case.get('classname') or '', case.get('name') or '', state))
    return cases


def main(argv):
    if len(argv) < 4 or argv[1] != '--since':
        raise SystemExit(__doc__)
    folder, since, selectors = argv[0], float(argv[2]), argv[3:]
    cases = read_cases(folder, since)
    problems = [f'{c}.{n} failed' for c, n, s in cases if s == 'failed']
    for selector in selectors:
        pattern = selector_regex(selector)
        matched = [(c, n, s) for c, n, s in cases if any(pattern.match(x) for x in candidates(c, n, selector))]
        passed = sum(1 for *_, s in matched if s == 'passed')
        print(f'{selector}: {len(matched)} matched, {passed} passed')
        if not matched:
            problems.append(f'{selector}: no case executed')
        problems += [f'{selector}: {c}.{n} was skipped (did not execute)' for c, n, s in matched if s == 'skipped']
    for p in problems:
        print(f'FAIL: {p}')
    if problems:
        return 1
    print(f'Selected tests: every selection executed ({len(selectors)} selectors, {len(cases)} cases in the results)')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
