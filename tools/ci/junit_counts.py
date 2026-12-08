#!/usr/bin/env python3
"""Print passed / failed / skipped counts from JUnit XML files, per suite and in total.

Counts come from the <testcase> elements themselves: a case with a <failure> or <error> failed, one with <skipped>
was skipped, any other passed. A suite's `tests`, `failures`, `errors` and `skipped` attributes are checked against
those cases, never added up on their own.

Fails (exit 1) when there are no JUnit XML files, when a file cannot be read as XML, when the files hold no
<testcase> element (a test job with no test case fails, however Gradle reported it), when every
test case was skipped (no test executed), when any test failed or errored (a failed
test case fails the counting step too, whatever the build tool's own step reported), or
when a suite's attributes are not non-negative whole numbers or disagree with the cases it lists (the results cannot
be trusted).

With --annotate, also writes GitHub Actions annotations: one ::error per failed test (its first lines, capped), one
::error with the reason for every other failure above, and a ::notice with the totals only when the results could be
trusted, so the counts and reasons can be read through the checks API without the run's logs.

Supported layout, and the only one counted: a <testsuite> root, or a <testsuites> root holding <testsuite> elements;
each suite holds <testcase>, <properties>, <system-out> and <system-err>; each case may hold <failure>, <error>,
<skipped>, <system-out>, <system-err>, <properties> and Surefire's flaky and rerun elements (Gradle's, the Android
test runner's and Surefire's layouts). Any other element anywhere, the same names in a namespace, or an element in
another place, fails the file, never counts as zero; so do <testsuites> totals that disagree with its suites' cases.
One rule decides each case: a <failure> or <error> element, or status="failed" (or "error"), is a failure; a
<skipped> element or a skipped status (skipped, disabled, ignored, not run) is a skip; an unknown status, or a skip
beside a passed status, fails the file.

Every entry under the directory is examined, whatever its name: one that cannot be examined, a folder that cannot be
listed, a link to a folder (not followed), or a result that is not a regular file fails the step, so a result can never
be missed. Result files are named *.xml in any letter case; a file reached twice (a link, a hard link) counts once.
Pass the folder of JUnit XML reports only: Gradle's test-results folder, the Android test runner's results folder, or
Surefire's reports folder. Other XML files fail the step (Failsafe's failsafe-summary.xml, TestNG's own
testng-results.xml), so point the step at a folder holding only TEST-*.xml reports.

Workflow commands are stopped (::stop-commands:: under a random token) while the results' names and paths are
printed, so none can become a command, wherever it sits on a line; then commands resume and only this script's own
annotations are printed: one ::error per failed case (its details together, cut to 900 characters; a failure with
no text is named by its element and type) and the counts notice, with titles and messages escaped as GitHub reads
them. GitHub keeps at most ten annotations of each kind per step; the job's log always has every failure. An outcome
attribute anywhere but where it is read (totals on suites, status on cases) fails the file. A case or suite whose status or totals are given only as namespaced attributes
fails the file, and so does a Surefire rerun failure without the case's own <failure> or <error>. A file with a
DOCTYPE fails too: no producer writes one, and declarations behind an unread external DTD could change the outcomes.

Usage: junit_counts.py [--annotate] <directory with JUnit XML files>
"""
import os
import pathlib
import re
import secrets
import stat
import sys
import xml.etree.ElementTree as ElementTree
from xml.parsers import expat

ANNOTATION_LIMIT = 900
OUTCOME_KEYS = ("tests", "failures", "errors", "skipped")
COUNT = re.compile(r"[0-9]{1,9}")  # ASCII digits only; no real suite lists a billion cases
UNREADABLE = (ElementTree.ParseError, OSError, ValueError, LookupError)  # bad XML, I/O, codec


LINE_BREAKS = re.compile("[\r\n\x0b\x0c\x1c\x1d\x1e\x85\u2028\u2029]")


COMMANDS: list[str] = []      # the annotations this run means to make, printed only once commands are resumed


def say(text: str) -> None:
    """Prints [text], one line, while workflow commands are stopped (see main): nothing from the results can become
    a command, wherever it sits on the line."""
    print(LINE_BREAKS.sub(" ", text))


def command(line: str) -> None:
    """Keeps an intended annotation, printed after the run's plain output once commands are resumed."""
    COMMANDS.append(line)


def annotation_text(text: str) -> str:
    """Escapes a message for a workflow command, cut to ANNOTATION_LIMIT characters."""
    text = text[:ANNOTATION_LIMIT]
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def property_text(text: str) -> str:
    """Escapes a workflow command's property value (a title), as GitHub reads it: %, CR, LF, colon and comma."""
    return (text[:ANNOTATION_LIMIT].replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
            .replace(":", "%3A").replace(",", "%2C"))


def has_doctype(data: bytes) -> bool:
    """[data] declares a DOCTYPE. Read by expat itself, so every encoding counts; raises like ElementTree on bad XML.
    The caller passes the same bytes it then counts, so both checks read one version of the file."""
    found = []
    parser = expat.ParserCreate()
    parser.StartDoctypeDeclHandler = lambda *_: found.append(True)
    try:
        parser.Parse(data, True)
    except expat.ExpatError as error:
        if not found:
            raise ElementTree.ParseError(str(error)) from None
    return bool(found)


def suite_problems(name: str, suite, cases: dict) -> list[str]:
    """Each way the suite's attributes are invalid or disagree with the cases it lists."""
    problems = []
    declared = {}
    for key in OUTCOME_KEYS:
        raw = suite.get(key)
        if raw is None:
            continue
        if not COUNT.fullmatch(raw.strip()):
            shown = raw if len(raw) <= 20 else raw[:20] + "…"
            problems.append(f"{name}: suite {suite.get('name')} has {key}={shown!r}, "
                            f"not a non-negative whole number (ASCII digits, at most 9)")
            continue
        declared[key] = int(raw.strip())
    if "tests" in declared and declared["tests"] != cases["run"]:
        problems.append(f"{name}: suite {suite.get('name')} says tests={declared['tests']} but lists {cases['run']}")
    if "failures" in declared or "errors" in declared:
        said = declared.get("failures", 0) + declared.get("errors", 0)
        if said != cases["failed"]:
            problems.append(f"{name}: suite {suite.get('name')} says failures+errors={said} "
                            f"but {cases['failed']} listed case(s) failed")
    if "skipped" in declared and declared["skipped"] != cases["skipped"]:
        problems.append(f"{name}: suite {suite.get('name')} says skipped={declared['skipped']} "
                        f"but {cases['skipped']} listed case(s) were skipped")
    return problems


def result_files(top: str) -> tuple[list[pathlib.Path], list[str]]:
    """Every result file (*.xml in any letter case) under [top], with the reasons the walk could not be trusted. Every
    entry is examined, whatever its name: one that cannot be examined, a folder that cannot be listed, a link to a
    folder (not followed) and a result that is not a regular file all fail the step, so a result can never be
    missed. A link to a file is followed; a broken one, or a folder named like a result, is returned and so reported
    as unreadable."""
    files, problems = [], []

    seen = set()                                          # (device, inode): a result reached twice counts once

    def add(path: str, info) -> None:
        if (info.st_dev, info.st_ino) not in seen:
            seen.add((info.st_dev, info.st_ino))
            files.append(pathlib.Path(path))

    def walk(top: str) -> None:
        folders = [top]                                    # a list, not recursion: any depth is read
        while folders:
            folder = folders.pop()
            try:
                with os.scandir(folder) as listing:
                    names = sorted(entry.name for entry in listing)
            except OSError as error:
                problems.append(f"{folder}: cannot be listed ({error.strerror}); a result in it would be missed")
                continue
            for name in names:
                path = os.path.join(folder, name)
                result = name.lower().endswith(".xml")
                try:
                    info = os.lstat(path)
                except OSError as error:
                    problems.append(f"{path}: cannot be examined ({error.strerror}); a result there would be missed")
                    continue
                if stat.S_ISLNK(info.st_mode):
                    try:
                        target = os.stat(path)
                    except FileNotFoundError:
                        if result:
                            files.append(pathlib.Path(path))      # a broken link: reported as unreadable
                        continue
                    except OSError as error:                      # its target exists but cannot be examined
                        problems.append(f"{path}: a link whose target cannot be examined ({error.strerror}); "
                                        f"a result there would be missed")
                        continue
                    if stat.S_ISDIR(target.st_mode):
                        problems.append(f"{path}: a link to a folder is not followed; a result in it would be missed")
                    elif result:
                        if stat.S_ISREG(target.st_mode):
                            add(path, target)
                        else:
                            problems.append(f"{path}: not a regular file; it is not read")
                elif stat.S_ISDIR(info.st_mode):
                    if result:
                        files.append(pathlib.Path(path))          # a folder named like a result: reported
                    else:
                        folders.append(path)
                elif result:
                    if stat.S_ISREG(info.st_mode):
                        add(path, info)
                    else:
                        problems.append(f"{path}: not a regular file; it is not read")

    if not os.path.isdir(top):
        return [], ([f"{top}: not a readable folder"] if os.path.lexists(top) else [])
    walk(top)
    return sorted(files), problems


# The only structure counted: each element's allowed children. Anything else in a file (another element, the same
# names in a namespace, an element in the wrong place) means the file is not one this script counts, and fails.
ALLOWED = {
    "testsuites": {"testsuite", "properties"},
    "testsuite": {"properties", "testcase", "system-out", "system-err"},
    "properties": {"property"},
    "property": set(),
    "testcase": {"failure", "error", "skipped", "system-out", "system-err", "properties",
                 "flakyFailure", "flakyError", "rerunFailure", "rerunError"},
    "failure": set(), "error": set(), "skipped": set(), "system-out": set(), "system-err": set(),
    "flakyFailure": {"stackTrace", "system-out", "system-err"}, "flakyError": {"stackTrace", "system-out", "system-err"},
    "rerunFailure": {"stackTrace", "system-out", "system-err"}, "rerunError": {"stackTrace", "system-out", "system-err"},
    "stackTrace": set(),
}
OUTCOME_FIELDS = {"tests", "failures", "errors", "skipped", "status"}  # read to decide or check outcomes
FIELDS_READ = {"testsuites": set(OUTCOME_KEYS), "testsuite": set(OUTCOME_KEYS), "testcase": {"status"}}
# Where each outcome field is read; anywhere else it could mean an outcome this script never counts, so it fails.
FAILED_STATUS = {"failed", "failure", "error", "errored"}
SKIPPED_STATUS = {"skipped", "skip", "disabled", "ignored", "notrun", "not_run"}
PASSED_STATUS = {"passed", "pass", "success", "succeeded", "run", "executed"}


def layout_problems(name: str, root) -> list[str]:
    """Each place [root]'s structure is not the one this script counts (see ALLOWED)."""
    if root.tag not in ("testsuite", "testsuites"):
        return [f"{name}: the root element is <{root.tag}>, not <testsuite> or <testsuites>"]
    problems = []

    def check(element, where: str) -> None:
        for key in element.attrib:
            local = key.split("}", 1)[1] if key.startswith("{") else key
            if local not in OUTCOME_FIELDS:
                continue
            if key.startswith("{"):
                problems.append(f"{name}: <{element.tag}> at {where} has a qualified {local} attribute, "
                                f"which this script does not read")
            elif local not in FIELDS_READ.get(element.tag, set()):
                problems.append(f"{name}: <{element.tag}> at {where} has {local}=, which this script reads only on "
                                + " and ".join(f"<{tag}>" for tag, read in FIELDS_READ.items() if local in read))
        for child in element:
            if child.tag not in ALLOWED[element.tag]:
                problems.append(f"{name}: <{child.tag}> inside <{element.tag}> at {where} is not counted")
            else:
                check(child, f"{where}/{child.tag}")
    check(root, root.tag)
    return problems


def outcome(case) -> tuple[str, str]:
    """(passed, failed or skipped, a problem or ""): one rule for every case. A failure or error element, or a failed
    status, is a failure; a skipped element or status, a skip; an unknown status, or a skip that contradicts a
    passed status, is a problem."""
    status = (case.get("status") or "").strip().lower()
    if status and status not in FAILED_STATUS | SKIPPED_STATUS | PASSED_STATUS:
        return "", f"case {case.get('name')} has status={case.get('status')!r}, which this script does not know"
    failed = case.find("failure") is not None or case.find("error") is not None
    if not failed and (case.find("rerunFailure") is not None or case.find("rerunError") is not None):
        return "", f"case {case.get('name')} has a rerun failure but no <failure> or <error>: an incomplete record"
    if failed or status in FAILED_STATUS:
        return "failed", ""
    skipped = case.find("skipped") is not None or status in SKIPPED_STATUS
    if skipped and status in PASSED_STATUS:
        return "", f"case {case.get('name')} has status={case.get('status')!r} and a <skipped> element"
    return ("skipped" if skipped else "passed"), ""


def main(argv: list[str]) -> int:
    """Runs the count with workflow commands stopped under a token no result can know, then resumes them and prints
    only the annotations this script made (GitHub's ::stop-commands::)."""
    token = secrets.token_hex(16)
    COMMANDS.clear()
    try:
        sys.stdout.reconfigure(errors="replace")       # a name the console cannot encode is shown, never a crash
    except (AttributeError, ValueError):
        pass
    print(f"::stop-commands::{token}")
    try:
        return count(argv)
    finally:
        print(f"::{token}::")
        for line in COMMANDS:
            print(line)


def count(argv: list[str]) -> int:
    annotate = "--annotate" in argv
    args = [arg for arg in argv if arg != "--annotate"]
    if len(args) != 1:
        print(__doc__)
        return 2

    def fail(reason: str) -> int:
        say(reason)
        if annotate:
            command(f"::error title=Test results::{annotation_text(reason)}")
        return 1

    files, untrusted = result_files(args[0])
    if not files and not untrusted:
        return fail(f"No JUnit XML files under {args[0]}: tests not run")
    totals = {"run": 0, "passed": 0, "failed": 0, "skipped": 0}
    for path in files:
        try:
            data = path.read_bytes()                     # read once: the DOCTYPE check and the count see one version
            if has_doctype(data):                       # no producer writes one; an unread external DTD can
                untrusted.append(f"{path.name}: has a DOCTYPE, which this script does not read")   # hide defaults
                continue
            root = ElementTree.fromstring(data)
        except UNREADABLE as error:
            untrusted.append(f"{path.name}: not readable as XML ({type(error).__name__}: {error})")
            continue
        layout = layout_problems(path.name, root)
        if layout:
            untrusted += layout
            continue
        suites = [root] if root.tag == "testsuite" else [child for child in root if child.tag == "testsuite"]
        file_cases = {"run": 0, "passed": 0, "failed": 0, "skipped": 0}
        for suite in suites:
            cases = {"run": 0, "passed": 0, "failed": 0, "skipped": 0}
            for case in suite.findall("testcase"):
                kind, problem = outcome(case)
                if problem:
                    untrusted.append(f"{path.name}: {problem}")
                    continue
                cases["run"] += 1
                cases[kind] += 1
                if kind != "failed":
                    continue
                problems = case.findall("failure") + case.findall("error")
                details = [("\n".join(part for part in ((p.get("message") or ""), (p.text or "")) if part).strip()
                            or f"<{p.tag}>" + (f" type={p.get('type')}" if p.get("type") else "")) for p in problems
                           ] or [f"status={case.get('status')}"]   # failed by its status alone; never an empty text
                for detail in details:
                    say(f"  FAILED {case.get('name')}: " + " | ".join(detail.splitlines()[:3]))
                if annotate:                                     # one annotation per failed case, every detail in it
                    title = property_text(f"{suite.get('name')}.{case.get('name')}")
                    command(f"::error title={title}::{annotation_text(chr(10).join(details))}")
            for key in totals:
                totals[key] += cases[key]
                file_cases[key] += cases[key]
            untrusted += suite_problems(path.name, suite, cases)
            say(f"{suite.get('name')}: passed={cases['passed']} failed={cases['failed']} skipped={cases['skipped']}")
        if root.tag == "testsuites":                     # the root's own totals, when it gives any
            untrusted += suite_problems(path.name, root, file_cases)
    summary = (f"run={totals['run']} passed={totals['passed']} failed={totals['failed']} "
               f"skipped={totals['skipped']}")
    say(f"TOTAL: {summary}")
    if untrusted:
        return fail("Inconsistent results, counts not trusted: " + "; ".join(untrusted))
    if annotate:
        command(f"::notice title=Test counts::{summary}")
    if totals["run"] == 0:
        return fail(f"No test case in the JUnit XML files under {args[0]}: tests not run")
    if totals["run"] == totals["skipped"]:
        return fail(f"Every test case under {args[0]} was skipped: no test executed")
    if totals["failed"]:
        say(f"{totals['failed']} test case(s) failed under {args[0]}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
