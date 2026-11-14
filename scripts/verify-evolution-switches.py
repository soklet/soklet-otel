"""Check every production switch for a forward-compatible top-level default.

The integration deliberately requires a top-level default in every production
switch, without API inventories, selector-type allowlists, or assumptions about
the currently known enum constants.
"""

import argparse
from pathlib import Path
import re
import sys


TOKENS = re.compile(
    r'//[^\n]*|/\*.*?\*/|""".*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|[A-Za-z_$][\w$]*|[^\s]',
    re.DOTALL,
)


def switches_without_default(source):
    tokens = [(match.group(), match.start()) for match in TOKENS.finditer(source)
              if not match.group().startswith(('//', '/*', '"', "'"))]
    missing = []
    switch_count = 0
    for index, (token, offset) in enumerate(tokens):
        if token != "switch":
            continue
        switch_count += 1
        cursor = index + 1
        if cursor >= len(tokens) or tokens[cursor][0] != "(":
            raise ValueError("Unrecognized switch syntax")
        parentheses = 1
        cursor += 1
        while cursor < len(tokens) and parentheses:
            current = tokens[cursor][0]
            parentheses += (current == "(") - (current == ")")
            cursor += 1
        if cursor >= len(tokens) or tokens[cursor][0] != "{":
            raise ValueError("Unrecognized switch body")
        depth = 1
        has_default = False
        cursor += 1
        while cursor < len(tokens) and depth:
            current = tokens[cursor][0]
            if current == "default" and depth == 1:
                has_default = True
            depth += (current == "{") - (current == "}")
            cursor += 1
        if depth:
            raise ValueError("Unclosed switch body")
        if not has_default:
            missing.append(source.count("\n", 0, offset) + 1)
    return switch_count, missing


def verify(project_directory):
    source_directory = Path(project_directory) / "src/main/java"
    if not source_directory.is_dir():
        raise ValueError(f"Missing production source directory: {source_directory}")
    count = 0
    problems = []
    for path in sorted(source_directory.rglob("*.java")):
        source = path.read_text()
        switches, missing = switches_without_default(source)
        count += switches
        problems.extend(f"{path}:{line}: production switch needs a forward-compatible default" for line in missing)
    if problems:
        raise ValueError("\n".join(problems))
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project-directory", type=Path, required=True)
    arguments = parser.parse_args()
    try:
        switches = verify(arguments.project_directory)
    except (ValueError, OSError) as error:
        print(f"Evolution switch verification failed: {error}", file=sys.stderr)
        return 1
    print(f"Verified {switches} production switches with forward-compatible defaults.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
