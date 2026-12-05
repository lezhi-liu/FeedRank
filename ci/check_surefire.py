"""Fail when the Maven test run executed no tests or skipped any (e.g. Testcontainers disabled without Docker).

Usage:
    python3 ci/check_surefire.py feed-api/target/surefire-reports
"""

import argparse
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("reports_dir", type=Path)
    args = ap.parse_args()

    totals = {"tests": 0, "skipped": 0, "failures": 0, "errors": 0}
    skipped_suites = []
    for report in sorted(args.reports_dir.glob("TEST-*.xml")):
        suite = ET.parse(report).getroot()
        for key in totals:
            totals[key] += int(suite.get(key, 0))
        if int(suite.get("skipped", 0)):
            skipped_suites.append(suite.get("name"))
    print(f"surefire: {totals}")
    if totals["tests"] == 0:
        print("No tests ran.", file=sys.stderr)
        return 1
    if skipped_suites:
        print(f"Skipped tests are not allowed in CI: {skipped_suites}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
