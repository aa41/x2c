#!/usr/bin/env python3
"""Summarizes JUnit XML results of every X2C module and fails if any test failed or none ran."""

import glob
import os
import sys
import xml.etree.ElementTree as ElementTree

root = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), ".."))
reports = sorted(
    path
    for path in glob.glob(os.path.join(root, "**", "build", "test-results", "**", "TEST-*.xml"), recursive=True)
    if "/compatibility/" not in path and "/.agent-workflows/" not in path
)
totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
failed = []
for report in reports:
    suite = ElementTree.parse(report).getroot()
    for key in totals:
        totals[key] += int(suite.get(key, 0))
    for case in suite.iter("testcase"):
        if case.find("failure") is not None or case.find("error") is not None:
            failed.append(f"{case.get('classname')}.{case.get('name')}")
    task = os.path.basename(os.path.dirname(report))
    module = os.path.relpath(report, root).split(os.sep + "build" + os.sep)[0]
    print(f"{module}:{task} {suite.get('name').split('.')[-1]}: {suite.get('tests')} tests, "
          f"{int(suite.get('failures', 0)) + int(suite.get('errors', 0))} failed")
print(f"JUnit total: {totals['tests']} tests, {totals['failures'] + totals['errors']} failed, "
      f"{totals['skipped']} skipped across {len(reports)} suites")
for name in failed:
    print(f"FAILED {name}", file=sys.stderr)
if failed or totals["tests"] == 0:
    sys.exit(1)
