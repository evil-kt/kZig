"""Make Zig analyze otherwise uncalled emitted functions by taking their addresses."""
from pathlib import Path
import collections, concurrent.futures, tempfile, subprocess, re, os, json, sys

work = Path(os.environ["SDK_WORK"])
zig = os.environ["ZIG"]
mode = sys.argv[1] if len(sys.argv)>1 else "slices"
def verify(job):
    label,path=job
    text=path.read_text()
    scope = 'kzt_program.' if 'const kzt_program = struct {' in text else ''
    functions = re.findall(r'^\s*fn (kz_[A-Za-z0-9_]+)\(',text,re.M)
    types = re.findall(r'^\s*(?:pub )?const (K_[A-Za-z0-9_]+) = ',text,re.M)
    # Addressable globals force semantic analysis even when no C entry was generated.
    for i,name in enumerate(functions):
        text += f'\nexport const kzig_stdlib_audit_{i}: *const anyopaque = @ptrCast(&{scope}{name});\n'
    for i,name in enumerate(types):
        text += f'\nexport const kzig_stdlib_size_{i}: usize = @sizeOf({name});\n'
    with tempfile.TemporaryDirectory(dir=work,prefix="zig-probe-") as directory:
        temp=Path(directory)
        (temp/"probe.zig").write_text(text)
        env=dict(os.environ,ZIG_LOCAL_CACHE_DIR=str(temp/"cache"))
        p=subprocess.run([zig,"build-obj","probe.zig","-O","ReleaseSmall","-j1","-femit-bin=probe.o"],
                          env=env,cwd=temp,capture_output=True,text=True,timeout=120)
        status = p.returncode==0 and (temp/'probe.o').stat().st_size>0
        if status and (functions or types):
            names=subprocess.check_output(["nm","probe.o"],cwd=temp,text=True)
            assert all(f'kzig_stdlib_audit_{i}' in names for i in range(len(functions)))
            assert all(f'kzig_stdlib_size_{i}' in names for i in range(len(types)))
        return dict(id=label,ok=status,functions=len(functions),types=len(types),
                    reason=p.stderr.splitlines()[0][:250] if not status else "")
if mode == "slices":
    jobs=[(f.parent.name,f) for f in sorted((work/mode).glob("part-*-outputs/files/*/*.zig"))]
elif mode=="whole":
    jobs=[(f.relative_to(work/"friend-outputs").as_posix()[:-4],f) for f in sorted((work/"friend-outputs").rglob("*.kt.zig"))]
else:
    jobs=[(f.parent.name,f) for f in sorted((work/mode).glob("part-*-outputs/files/*/*.zig"))]
assert len(jobs)>0 and len(jobs)==len({key for key,_ in jobs})
print("Checking",len(jobs),mode,flush=True)
with (work/(mode+"-objects.jsonl")).open("w") as stream, concurrent.futures.ThreadPoolExecutor(2) as pool:
    counter=collections.Counter()
    for r in pool.map(verify,jobs):
        print(json.dumps(r),file=stream,flush=True)
        counter[r["ok"]]+=1
    print("Checked",counter)
