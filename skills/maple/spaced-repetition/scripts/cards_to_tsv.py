#!/usr/bin/env python3
"""Convert question/answer/tags CSV to HTML-escaped UTF-8 TSV with a field header."""
import argparse
import csv
import html
import json
from pathlib import Path
import sys


def escape(value):
    return html.escape(value).replace("\r\n", "\n").replace("\r", "\n").replace("\n", "<br>").replace("\t", "&#9;")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path")
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    output = Path(args.out)
    try:
        rows = []
        with open(args.path, encoding="utf-8-sig", newline="") as source:
            reader = csv.DictReader(source)
            if not reader.fieldnames or not {"question", "answer"} <= set(reader.fieldnames):
                raise ValueError("CSV requires question and answer columns")
            for number, row in enumerate(reader, 2):
                if not row.get("question") or not row.get("answer"):
                    raise ValueError(f"Missing question or answer on row {number}")
                rows.append([escape(row["question"]), escape(row["answer"]), escape(row.get("tags") or "")])
        with output.open("x", encoding="utf-8", newline="") as target:
            writer = csv.writer(target, delimiter="\t", lineterminator="\n")
            writer.writerow(["question", "answer", "tags"])
            writer.writerows(rows)
        print(json.dumps({"cards": len(rows), "output": str(output)}, ensure_ascii=False))
        return 0
    except (OSError, ValueError, UnicodeError, csv.Error) as error:
        print(json.dumps({"error": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
