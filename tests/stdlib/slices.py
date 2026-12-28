"""Compile each exact non-expect declaration in its original file preamble, no Kotlin text edits."""
from pathlib import Path
import json, os, subprocess, tempfile

root, work = [Path(os.environ[k]) for k in ("SDK_INPUT", "SDK_WORK")]
cp = os.pathsep.join([str(work / "adapter"), str(work / "probe"), os.environ["SDK_CP"]])
java = str(Path(os.environ["JAVA_HOME"]) / "bin/java")
inventory = [json.loads(line) for line in (work / "inventory.jsonl").open()]
jobs = []
for file in inventory:
    if file["layer"] != "commonMain":
        continue
    ds = [x for x in file["declarations"] if x["ownerIndex"] == -1]
    if not ds:
        continue
    raw = (root / file["path"]).read_text().encode("utf-16le")
    preamble = raw[:ds[0]["start"] * 2]
    for t in ds:
        if "expect" in t["flags"]:
            continue
        code = preamble + raw[t["start"] * 2:t["end"] * 2]
        jobs.append((file['path'], t['index'], code.decode("utf-16le")))

assert len(jobs) == 4535
destination = work / "slices"
destination.mkdir(exist_ok=True)
with (destination / "input.jsonl").open('w') as stream:
    for i,(path, index, _) in enumerate(jobs):
        print(json.dumps({"id": f"d{i:04d}", "path": path, "index": index}),file=stream)
for start in range(0, len(jobs), 600):
    group = jobs[start:start+600]
    report = destination / f"part-{start:04d}.jsonl"
    if os.environ.get("KZIG_RESUME")=="1" and report.exists() and len(report.read_text().splitlines())==len(group):
        continue
    with tempfile.TemporaryDirectory(prefix="declarations-",dir=work) as tmp:
        for i, (path,index,code) in enumerate(group, start):
            target = Path(tmp)/"files"/f"d{i:04d}"/Path(path).name
            target.parent.mkdir(exist_ok=True,parents=True)
            target.write_text(code + "\n", encoding="utf-8")
        print("Starting",start,len(group),flush=True)
        subprocess.run([java, "-Xmx1180m", "-XX:ActiveProcessorCount=4", "-cp", cp,
                        "ProbeKt",tmp,report,"files"],check=True,
                       env=dict(os.environ,KZIG_STDLIB_FRIEND="1",KZIG_AUDIT_BATCH="0"))
        assert len(report.read_text().splitlines())==len(group)
