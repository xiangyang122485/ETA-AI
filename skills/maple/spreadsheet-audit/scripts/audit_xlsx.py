#!/usr/bin/env python3
"""Read OOXML formula diagnostics without recalculating or modifying a workbook."""
import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
import zipfile

NS = {"s": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}
MAX_XML_BYTES = 32 * 1024 * 1024


def xml(archive, name):
    info = archive.getinfo(name)
    if info.file_size > MAX_XML_BYTES:
        raise ValueError(f"XML member exceeds {MAX_XML_BYTES} bytes: {name}")
    return ET.fromstring(archive.read(name))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path")
    args = parser.parse_args()
    try:
        with zipfile.ZipFile(args.path) as archive:
            workbook = xml(archive, "xl/workbook.xml")
            hidden = [sheet.attrib["name"] for sheet in workbook.findall("s:sheets/s:sheet", NS)
                      if sheet.attrib.get("state") in {"hidden", "veryHidden"}]
            worksheets = []
            for name in sorted(archive.namelist()):
                if not re.fullmatch(r"xl/worksheets/sheet[0-9]+\.xml", name):
                    continue
                report = {"path": name, "formula_count": 0, "missing_formula_cache": [], "errors": []}
                for cell in xml(archive, name).findall(".//s:sheetData/s:row/s:c", NS):
                    value = cell.find("s:v", NS)
                    if cell.find("s:f", NS) is not None:
                        report["formula_count"] += 1
                        if value is None or value.text is None:
                            report["missing_formula_cache"].append(cell.attrib.get("r", ""))
                    if cell.attrib.get("t") == "e":
                        report["errors"].append({"cell": cell.attrib.get("r", ""), "value": value.text if value is not None else ""})
                worksheets.append(report)
            links = sorted(name for name in archive.namelist()
                           if re.fullmatch(r"xl/externalLinks/externalLink[0-9]+\.xml", name))
        print(json.dumps({"hidden_sheets": hidden, "external_links": links, "worksheets": worksheets,
                          "recalculated": False}, ensure_ascii=False))
        return 0
    except (OSError, ValueError, KeyError, ET.ParseError, zipfile.BadZipFile) as error:
        print(json.dumps({"error": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
