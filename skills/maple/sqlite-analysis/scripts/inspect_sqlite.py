#!/usr/bin/env python3
"""Inspect the schema of an existing SQLite database using a read-only connection."""
import argparse
import json
from pathlib import Path
import sqlite3
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path")
    args = parser.parse_args()
    try:
        path = Path(args.path).resolve(strict=True)
        with sqlite3.connect(path.as_uri() + "?mode=ro", uri=True) as connection:
            connection.execute("PRAGMA query_only=ON")
            connection.row_factory = sqlite3.Row
            objects = [dict(row) for row in connection.execute(
                "SELECT type, name, tbl_name, sql FROM sqlite_schema "
                "WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name"
            )]
            version = connection.execute("PRAGMA user_version").fetchone()[0]
        print(json.dumps({"path": str(path), "user_version": version, "objects": objects}, ensure_ascii=False))
        return 0
    except (OSError, sqlite3.Error) as error:
        print(json.dumps({"error": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
