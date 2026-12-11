"""Build or verify the observed-behavior page from a fresh Maven test run."""

import argparse
import difflib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[1]
PAGE = ROOT / "docs" / "verified-behavior.md"
SECTIONS = {"00-api", "01-fail-fast", "02-replay", "03-claim", "04-budget"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--write", action="store_true", help="update the checked-in page")
    args = parser.parse_args()
    mvn = shutil.which("mvn")
    if not mvn:
        parser.error("Maven (mvn) not found on PATH")

    with tempfile.TemporaryDirectory() as directory:
        env = dict(os.environ, AGENT_RUNTIME_PROBE_DIR=directory)
        subprocess.run([mvn, "test"], cwd=ROOT, env=env, check=True)
        sections = sorted(Path(directory).glob("*.md"))
        observed = {section.stem for section in sections}
        if observed != SECTIONS:
            parser.exit(1, f"Probe set mismatch: missing={SECTIONS - observed}, extra={observed - SECTIONS}\n")
        page = "# 已验证的运行行为\n\n<!-- 由 scripts/behavior_docs.py 生成，请勿手工编辑。 -->\n\n"
        page += "\n".join(section.read_text(encoding="utf-8") for section in sections)

    current = PAGE.read_text(encoding="utf-8") if PAGE.exists() else ""
    if page == current:
        print("Verified: docs/verified-behavior.md")
    elif args.write:
        with tempfile.NamedTemporaryFile(dir=PAGE.parent, delete=False) as output:
            output.write(page.encode("utf-8"))
        os.replace(output.name, PAGE)
        print("Updated: docs/verified-behavior.md")
    else:
        print("".join(difflib.unified_diff(current.splitlines(True), page.splitlines(True),
                                           fromfile="checked-in", tofile="observed")))
        parser.exit(1, "Documentation differs; run python scripts/behavior_docs.py --write\n")


if __name__ == "__main__":
    main()
