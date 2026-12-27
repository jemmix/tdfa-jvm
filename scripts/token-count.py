#!/usr/bin/env python3
"""Token census: how much code the tree holds, counted in lexemes.

Bytes and lines reward compression tricks (long lines, short names); a
lexeme count does not. One lexeme = one identifier, keyword, number,
operator, or whole literal. Comments and whitespace are not code and are
not counted.

    scripts/token-count.py                      # per tree, both lanes
    scripts/token-count.py --files core asm     # per file, largest first
    scripts/token-count.py --baseline HEAD      # delta against a git ref
    scripts/token-count.py --json               # machine-readable

Production = main source sets. Everything else (tests, benchmarks,
generated Unicode tables, tooling) is reported separately and never
mixed into the production figure.
"""
import argparse
import json
import os
import re
import subprocess
import sys
from collections import defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

LEXEME = re.compile(
    r"""(?P<skip>\s+|//[^\n]*|/\*.*?\*/)
      | (?P<lit>
            "(?:\\.|[^"\\\n])*"        # string
          | '(?:\\.|[^'\\\n])+'        # char
          | 0[xX][0-9a-fA-F_]+\w*      # hex
          | [\d_][\d_.]*[fFdDlL]?      # decimal / float
        )
      | (?P<word>[A-Za-z_$][\w$]*)
      | (?P<op>>>>=?|<<=?|>>=?|==|!=|<=|>=|&&|\|\||\+\+|--|\+=|-=|\*=|/=|%=|&=|\|=|\^=|->|::|[^\s])
    """,
    re.VERBOSE | re.DOTALL,
)

PRODUCTION = ("core/src/main", "asm/src/main", "src/main", "re2j/src/main", "lib/pikesim/src/main")
GENERATED = ("unicode/", "vendor/")
FILE_RE = re.compile(r"\.java$")


def count(text):
    """(lexemes, numeric literals in the lexeme count)."""
    n = k = 0
    for m in LEXEME.finditer(text):
        g = m.lastgroup
        if g == "skip":
            continue
        n += 1
        if g == "lit" and m.group(0)[0] in "0123456789":
            k += 1
    return n, k


def bucket(path):
    if path.startswith(GENERATED):
        return "generated"
    if path.startswith(PRODUCTION):
        return "production"
    if path.startswith(("tests/", "testlib/")):
        return "tests"
    if path.startswith("benchmarks/"):
        return "benchmarks"
    return "other"


def census(ref=None):
    """{path: (lexemes, numerics)} for tracked .java files at HEAD (ref=None: working tree)."""
    if ref is None:
        files = subprocess.check_output(
            ["git", "-C", ROOT, "ls-files", "--", "*.java"], text=True
        ).split("\n")
        out = {}
        for f in filter(None, files):
            p = os.path.join(ROOT, f)
            if os.path.isfile(p):
                with open(p, encoding="utf-8", errors="replace") as h:
                    out[f] = count(h.read())
        return out
    ls = subprocess.check_output(
        ["git", "-C", ROOT, "ls-tree", "-r", "--name-only", ref, "--", "*.java"], text=True
    ).split("\n")
    out = {}
    for f in filter(None, ls):
        blob = subprocess.check_output(["git", "-C", ROOT, "show", f"{ref}:{f}"])
        out[f] = count(blob.decode("utf-8", "replace"))
    return out


def summarize(per_file):
    """{bucket: (lexemes, numerics)}: the second column is table data in
    source form (Unicode ranges, folds), not logic."""
    by = defaultdict(lambda: [0, 0])
    for f, (n, k) in per_file.items():
        b = by[bucket(f)]
        b[0] += n
        b[1] += k
    by["total"] = [sum(n for n, _ in by.values()), sum(k for _, k in by.values())]
    return {k: tuple(v) for k, v in by.items()}


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--files", nargs="*", metavar="PREFIX", help="per-file table, filtered by path prefixes")
    ap.add_argument("--baseline", metavar="REF", help="delta against a git ref")
    ap.add_argument("--limit", type=int, default=40)
    ap.add_argument("--json", action="store_true")
    a = ap.parse_args()

    now = census()
    base = census(a.baseline) if a.baseline else None
    if a.json:
        print(json.dumps({"now": now, "summary": summarize(now),
                          "baseline": summarize(base) if base else None}, indent=1))
        return

    def row(label, cur, old):
        if old is None:
            print(f"{label:<12}{cur[0]:>9} {cur[1]:>8} {cur[0] - cur[1]:>8}")
        else:
            oc, nc = old[0] - old[1], cur[0] - cur[1]
            pct = (100.0 * nc / oc) if oc else 0.0
            print(f"{label:<12}{cur[0]:>9} {cur[1]:>8} {nc:>8}  was {oc:>8}  {pct:6.1f}%")

    print("java lexemes          all  numeric    code")
    s, b = summarize(now), summarize(base) if base else {}
    for k in ("production", "generated", "tests", "benchmarks", "other", "total"):
        row(k, s.get(k, (0, 0)), b.get(k) if base else None)

    if a.files:
        items = sorted(((n, f) for f, n in now.items() if f.startswith(tuple(a.files))),
                       key=lambda t: -t[0][0])
        print(f"\n{'all':>8} {'numeric':>7} {'code':>7}  {'delta':>7}  file")
        for n, f in items[: a.limit]:
            d = (n[0] - n[1]) - (base[f][0] - base[f][1]) if base else None
            print(f"{n[0]:>8} {n[1]:>7} {n[0] - n[1]:>7}  {(('%+d' % d) if base else ''):>7}  {f}")


if __name__ == "__main__":
    sys.exit(main())
