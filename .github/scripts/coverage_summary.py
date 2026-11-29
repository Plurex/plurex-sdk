"""Prints a markdown table of line and branch coverage per module from JaCoCo XML reports."""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path

MODULE_REPORTS = "*/build/reports/jacoco/test/jacocoTestReport.xml"


def counters(report: Path) -> dict[str, tuple[int, int]]:
    root = ET.parse(report).getroot()
    return {
        c.get("type"): (int(c.get("covered")), int(c.get("covered")) + int(c.get("missed")))
        for c in root.findall("counter")
    }


def percent(totals: dict[str, tuple[int, int]], kind: str) -> str:
    covered, total = totals.get(kind, (0, 0))
    return f"{100 * covered / total:.1f}% ({covered}/{total})" if total else "-"


def main(root: Path) -> None:
    print("## Test coverage\n")
    print("| Module | Lines | Branches |")
    print("| --- | --- | --- |")
    for report in sorted(root.glob(MODULE_REPORTS)):
        totals = counters(report)
        module = report.relative_to(root).parts[0]
        print(f"| {module} | {percent(totals, 'LINE')} | {percent(totals, 'BRANCH')} |")


if __name__ == "__main__":
    main(Path(sys.argv[1] if len(sys.argv) > 1 else "."))
