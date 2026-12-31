#!/usr/bin/env python3
"""Read-only CSV shape and missing-value profile (Python standard library)."""
import argparse
from collections import Counter
import csv
import json
import sys


def profile(path, encoding="utf-8-sig", delimiter=None):
    with open(path, encoding=encoding, newline="") as handle:
        sample = handle.read(8192)
        handle.seek(0)
        if not sample:
            raise ValueError("CSV file is empty")
        if delimiter is None:
            try:
                delimiter = csv.Sniffer().sniff(sample, delimiters=",;\t|").delimiter
            except csv.Error:
                delimiter = ","
        if len(delimiter) != 1:
            raise ValueError("Delimiter must be one character")
        reader = csv.reader(handle, delimiter=delimiter, strict=True)
        headers = next(reader)
        if not headers:
            raise ValueError("CSV header is empty")
        columns = [{"index": i, "name": name, "empty": 0} for i, name in enumerate(headers)]
        rows, ragged_count, ragged = 0, 0, []
        for row in reader:
            rows += 1
            if len(row) != len(headers):
                ragged_count += 1
                if len(ragged) < 100:
                    ragged.append(reader.line_num)
            for index, column in enumerate(columns):
                if index >= len(row) or row[index] == "":
                    column["empty"] += 1
        return {"rows": rows, "delimiter": delimiter, "columns": columns,
                "duplicate_headers": sorted(name for name, count in Counter(headers).items() if count > 1),
                "ragged_row_count": ragged_count, "ragged_row_lines": ragged}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path")
    parser.add_argument("--encoding", default="utf-8-sig")
    parser.add_argument("--delimiter")
    args = parser.parse_args()
    try:
        print(json.dumps(profile(args.path, args.encoding, args.delimiter), ensure_ascii=False))
        return 0
    except (OSError, ValueError, UnicodeError, csv.Error, LookupError) as error:
        print(json.dumps({"error": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
