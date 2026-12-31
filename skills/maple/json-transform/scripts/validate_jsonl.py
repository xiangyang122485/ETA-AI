#!/usr/bin/env python3
"""Validate every nonblank JSONL line; report locations, not source payloads."""
import argparse
from collections import Counter
import json
import sys


def reject_constant(value):
    raise ValueError(f"Non-standard JSON constant: {value}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path")
    args = parser.parse_args()
    valid, blank, error_count = 0, 0, 0
    errors, kinds = [], Counter()
    try:
        with open(args.path, encoding="utf-8-sig") as handle:
            for number, line in enumerate(handle, 1):
                if not line.strip():
                    blank += 1
                    continue
                try:
                    value = json.loads(line, parse_constant=reject_constant)
                    kinds[type(value).__name__] += 1
                    valid += 1
                except ValueError as error:
                    error_count += 1
                    if len(errors) < 100:
                        errors.append({"line": number, "message": str(error)})
        print(json.dumps({"valid": valid, "blank": blank, "types": dict(kinds),
                          "error_count": error_count, "errors": errors}, ensure_ascii=False))
        return 1 if error_count else 0
    except (OSError, UnicodeError) as error:
        print(json.dumps({"error": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
