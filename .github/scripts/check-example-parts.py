#!/usr/bin/env python3
"""Check that the clients' examples are the same programs, with the same parts marked in each.

The documentation shows a part of an example in every language at once: from a comment "region <name>" to the next
"endregion". It cannot show a program or a part that one client lacks, and a reader cannot use a part that stops inside
a block. A name used twice in a program is one part, in pieces.
"""

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
EXAMPLES = {
    "Python": ("gateway-client-python/examples", "*.py"),
    "Kotlin": ("gateway-client-kotlin/examples", "*.kt"),
    "C#": ("gateway-client-csharp/examples", "*.cs"),
    "TypeScript": ("gateway-client-typescript/examples", "*.ts"),
    "Go": ("gateway-client-go/examples", "*/main.go"),
    "Rust": ("gateway-client-rust/examples", "*.rs"),
}
MARK = re.compile(r"\s*(?:#|//) (?:region ([a-z0-9-]+)|(endregion))\s*")


def parts(file: Path) -> dict[str, list[str]]:
    """The lines of each part that a program marks."""
    found: dict[str, list[str]] = {}
    opened = None
    for number, line in enumerate(file.read_text().splitlines(), 1):
        mark = MARK.fullmatch(line)
        if mark and bool(mark[2]) != bool(opened):
            sys.exit(f"{file.relative_to(ROOT)}:{number}: a region starts inside another, or ends twice")
        if mark:
            opened = mark[1]
            if opened:
                found.setdefault(opened, [])
        elif opened and line.strip():
            found[opened].append(line)
    if opened:
        sys.exit(f"{file.relative_to(ROOT)}: region {opened} is not ended")
    return found


def whole(lines: list[str]) -> bool:
    """Whether every brace the part opens is closed in it."""
    code = re.sub(r'"(?:\\.|[^"\\\n])*"|`[^`]*`|//.*', "", "\n".join(lines))
    return bool(lines) and code.count("{") == code.count("}")


programs: dict[str, dict[str, dict[str, list[str]]]] = {}
for language, (directory, pattern) in EXAMPLES.items():
    for file in (ROOT / directory).glob(pattern):
        name = file.parent.name if file.name == "main.go" else file.stem
        programs.setdefault(re.sub("[_-]", "", name).lower(), {})[language] = parts(file)

wrong = 0
for name, found in sorted(programs.items()):
    every = set().union(*found.values())
    for language in EXAMPLES:
        if language not in found:
            print(f"{name}: there is no {language} example")
            wrong += 1
        elif lacks := every - found[language].keys():
            print(f"{name}: the {language} example does not mark {', '.join(sorted(lacks))}")
            wrong += 1
    for language, marked in found.items():
        for part, lines in marked.items():
            # The part "setup" may open the function that the parts after it are in. Python has no braces.
            if part != "setup" and language != "Python" and not whole(lines):
                print(f"{name}: the {language} example's part {part} is empty or stops inside a block")
                wrong += 1
print(f"{len(programs)} examples in {len(EXAMPLES)} languages, {wrong} faults")
sys.exit(1 if wrong or not programs else 0)
