"""Check local links, named anchors, fenced examples, and roadmap ids."""
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[2]
docs = [ROOT / "README.md", ROOT / "TODO.md", *sorted((ROOT / "docs").glob("*.md"))]
errors = []
checked = 0
for page in docs:
    body = page.read_text(encoding="utf-8")
    title = page.relative_to(ROOT)
    if len(re.findall(r"^```", body, flags=re.M)) % 2:
        errors.append(f"{title}: unmatched fence")
    plain = re.sub(r"^```.*?^```", "", body, flags=re.M | re.S)
    for link in re.findall(r"\[[^\]]+\]\(([^)]+)\)", plain):
        if link.startswith(("https:", "http:", "mailto:")):
            continue
        path, _, anchor = link.partition("#")
        target = (page.parent / path).resolve() if path else page
        if not target.is_relative_to(ROOT) or not target.exists():
            errors.append(f"{title}: broken path {link}")
        elif anchor and f'id="{anchor}"' not in target.read_text(encoding="utf-8"):
            errors.append(f"{title}: unknown anchor {link}")
        checked += 1

roadmap = (ROOT / "TODO.md").read_text(encoding="utf-8")
ids = re.findall(r"^- \[[ x]\] \*\*([EMF]\d+(?:\.\d+)?)\*\*", roadmap, flags=re.M)
if len(ids) != len(set(ids)):
    errors.append("TODO.md: duplicate task ids")
for number in range(9):
    if not any(name.startswith(f"M{number}.") for name in ids):
        errors.append(f"TODO.md: no tasks in M{number}")
if errors:
    raise SystemExit("\n".join(errors))
print(f"PASS {len(docs)} documents, {checked} local links, {len(ids)} task ids")
