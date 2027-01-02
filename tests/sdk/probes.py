"""Run the same Int -> Int probes on Kotlin/JVM and the installed kZig toolchain."""
import json
from run import OUT, KZIG, CC, ZIG, INPUTS, check, run, compile_jvm


def exercise(group, cases, support="", klib=None, modes=("Debug", "ReleaseFast"), inputs=INPUTS,
             flags=("--gc-stress",), required=(), arena=False, jvm_prelude="", assertions=False):
    folder = OUT / group
    folder.mkdir(exist_ok=True, parents=True)
    c = ['#include "probe.h"', '#include <stdio.h>',
         'int main(void) {',
         '    int32_t values[] = {' + ', '.join(map(str, inputs)) + '};',
         '    for (unsigned i=0; i<sizeof values / sizeof *values; ++i) {',
         '        int32_t n=values[i];']
    jvm, native = [support,jvm_prelude], ["import kzig.*", support]
    runner = ['fun main() {', '    for(n in intArrayOf(' + ','.join(map(str, inputs)) + ')) {']
    for key, body in cases.items():
        name = "probe_" + key
        impl = f"fun {name}(n: Int): Int {{\n    " + body.strip().replace("\n","\n    ") + "\n}"
        jvm.append(impl)
        if arena:
            native.append(impl.replace("fun probe_", "private fun inner_"))
            native.append(f"@CExport fun {name}(n: Int): Int = arena {{ inner_{key}(n) }}")
        else:
            native.append("@CExport " + impl)
        runner.append(f'        println("{key} $n " + {name}(n))')
        c.append(f'        printf("{key} %d %d\\n", (int)n, (int){name}(n));')
        c.append(f'        if (kzig_last_error()) {{ fprintf(stderr, "{key} %d: %d\\n", (int)n, (int)kzig_last_error()); return 1; }}')
    runner.extend(["    }", "}"])
    c.extend(["    }", "    return 0;", "}"])
    (folder/"Probe.kt").write_text("\n".join(native) + "\n")
    (folder/"ProbeJvm.kt").write_text("\n".join(jvm + runner) + "\n")
    (folder/"caller.c").write_text("\n".join(c) + "\n")
    library = ["--core-klib", klib] if klib else []
    dump = run(KZIG, "compile", "Probe.kt", "--sdk=core", "--emit-index", "--dump-sdk", "--emit-header",
               "-o", "probe.zig", *flags, *library, cwd=folder)
    (folder/"bindings.txt").write_text(dump)
    index = json.loads((folder/"probe.kzig.json").read_text())
    bindings = index["sdkBindings"]
    print(f"{group} SDK bindings {len(bindings)}, probes {len(cases)}", flush=True)
    for name in required:
        check(any(name in link["signature"] for link in bindings), f"{group}: missing SDK binding for {name}")
    if not modes:
        return
    expected = compile_jvm(folder/"ProbeJvm.kt", "ProbeJvmKt", assertions=assertions)
    (folder/"jvm.txt").write_text(expected)
    wanted = expected.splitlines()
    check(len(wanted) == len(inputs)*len(cases), group+" oracle size")
    for mode in modes:
        run(ZIG, "build-obj", "probe.zig", "-O", mode, "-j2", "-femit-bin=probe.o", cwd=folder)
        run(CC, "-Wall", "-Wextra", "-Werror", "-std=c11", "caller.c", "probe.o", "-lm", "-o", mode, cwd=folder)
        observed = run(folder/mode, cwd=folder)
        (folder/(mode+".txt")).write_text(observed)
        got = observed.splitlines()
        errors = [(a,b) for a,b in zip(wanted, got) if a != b]
        check(len(got)==len(wanted) and not errors, (group,mode,len(got),len(wanted),len(errors),errors[:6]))
        print(f"PASS {group} {mode}, {len(got)} JVM comparisons", flush=True)
    return dict(cases=len(cases), sources=len(bindings), comparisons_per_mode=len(wanted))
