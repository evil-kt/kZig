"""Build a single offline, searchable report. No embedded source bodies or network requests."""
from pathlib import Path
import csv, json
from model import OUT

def data(name):
    with (OUT/(name+".csv")).open(encoding="utf-8-sig",newline="") as file:
        return list(csv.DictReader(file))

def main():
    model={}
    # Store the common catalog once, plus only the extra columns for the other views.
    for table,name in [("common","common"),("actual","expect-all"),("members","expect-members"),("passed","verified")]:
        rows=data(name)
        fields=list(rows[0])
        model[table]=[fields]+[[t[f] for f in fields] for t in rows]
    template=Path(__file__).with_suffix(".html").read_text()
    payload=json.dumps(model,ensure_ascii=False,separators=(",",":")).replace("<","\\u003c")
    assert template.count("__TABLES__")==1
    page=template.replace("__TABLES__",payload)
    (OUT/"index.html").write_text(page,encoding="utf-8")
    print("Generated offline explorer",len(page.encode()),"bytes")
if __name__=="__main__":main()
