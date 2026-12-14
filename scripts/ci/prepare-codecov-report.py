import re
import sys
from pathlib import Path
from xml.etree import ElementTree


# Match the Bash uploader's Kotlin exclusions for comparable project coverage.
EXCLUDED_LINE = re.compile(r"\s*(?:[{}]\s*(?://.*)?|/\*|\*/)\s*")


def prepare_report(report_path, output_path):
    report = ElementTree.parse(report_path)
    for package in report.findall("./package"):
        for source in package.findall("./sourcefile"):
            path = Path("app/src/main/kotlin", package.get("name"), source.get("name"))
            if path.suffix == ".kt" and path.is_file():
                filter_lines(source, path.read_text(encoding="utf-8").splitlines())
    report.write(output_path, encoding="utf-8", xml_declaration=True)


def filter_lines(source, lines):
    for entry in source.findall("./line"):
        number = int(entry.get("nr"))
        if number > len(lines) or EXCLUDED_LINE.fullmatch(lines[number - 1]):
            source.remove(entry)


if __name__ == "__main__":
    prepare_report(*sys.argv[1:])
