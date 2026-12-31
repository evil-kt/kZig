"""Check v3 trees and inject only typed C harness declarations."""
from pathlib import Path


def compile_trees(jobs, compile_jobs):
    batch = [[*job[:-2], "--zig-backend=direct", "-o", Path(job[-1]).with_suffix(".kza")] for job in jobs]
    compile_jobs(batch)
    for job in batch:
        path = job[-1]
        head, words, stream = path.read_bytes().split(b"\n\n", 2)
        if not head.startswith(b"kzig-ast-v3 ") or not words or not stream.split():
            raise ValueError(f"empty tree {path}")
        if path.with_suffix(".zig").exists() or path.with_suffix(".kzast").exists():
            raise ValueError(f"source output alongside {path}")
        lines = head.splitlines()[1:]
        if any(line.split()[0] in (b"expression", b"statements") for line in lines):
            raise AssertionError(f"template node in {path}")
        if not lines[-1].startswith(b"root 0 0 "):
            raise AssertionError(f"incomplete root in {path}")


def append_observer(path):
    """Append the harness's declarations as post-order nodes, never extra source."""
    original = path.parent / "unmodified" / path.name
    original.parent.mkdir(exist_ok=True)
    original.write_bytes(path.read_bytes())
    header, table, stream = path.read_text().split("\n\n", 2)
    events = header.splitlines()
    _, _, _, count, arity = events.pop().split()
    pos = int(count)
    words = table.splitlines()
    ids = {word: i for i, word in enumerate(words, 1)}
    added = []

    def node(kind, *parts, main=0):
        return kind, parts, main

    def emit(spec):
        nonlocal pos
        kind, parts, main = spec
        start = pos
        children = 0
        for i, part in enumerate(parts):
            if i == main:
                center = pos
            if isinstance(part, tuple):
                emit(part)
                children += 1
            else:
                if part not in ids:
                    words.append(part)
                    ids[part] = len(words)
                added.append(str(ids[part]))
                pos += 1
        events.append(f"{kind} {start} {center} {pos} {children}")

    def ident(value):
        return node("identifier", value)

    def member(value, field):
        return node("member", value, ".", field, main=1)

    def method(value, name, *args):
        return node("call", member(value, name), "(", *args, ")", main=1)

    def hook(name, arg="event", kind="u32", result="void"):
        return node("prototype", "pub", "extern", "fn", name, "(", arg, ":", ident(kind), ")", ident(result), ";", main=2)

    def fn(name, result, expr, public=False):
        body = node("block", "{", expr, ";", "}")
        return node("function", "pub" if public else "export", "fn", name, "(", ")", result, body, main=1)

    test = path.stem
    if test == "workers":
        roots = [hook("kzig_fail_worker_start", "i", "usize", "bool")]
    elif test == "monitors":
        roots = [hook("kzig_monitor_event")]
    elif test == "blocking":
        roots = [node("prototype", "pub", "extern", "fn", "kzig_input_event", "(", ")", ident("void"), ";", main=2)]
    else:
        roots = [hook("kzig_trace")]
        if test in ("arenas", "snapshot", "contexts"):
            roots.append(hook("kzig_gc_event"))
        if test == "manual":
            # Typed equivalent of manual_observer.zig.
            mem = member(ident("kzt_runtime"), "kzt_std")
            pool = ident("kztest_pool")
            storage = node("array_type", "[", node("number", "8"), "]", ident("u8"))
            fixed = member(member(mem, "heap"), "FixedBufferAllocator")
            roots += [
                node("local_aligned", "var", "kztest_bytes", ":", storage, "align", "(", node("number", "8"),
                     ")", "=", ident("undefined"), ";"),
                node("binding", "var", "kztest_pool", "=", method(fixed, "init", node("prefix", "&", ident("kztest_bytes"))), ";"),
                fn("kzig_manual_allocator", member(member(mem, "mem"), "Allocator"),
                   node("return", "return", method(pool, "allocator")), True),
                fn("kztest_reset", ident("void"), method(pool, "reset")),
                fn("kztest_bytes_used", ident("usize"), node("return", "return", member(pool, "end_index"))),
            ]
    for decl in roots:
        emit(decl)
        added.append("0")
    events.append(f"root 0 0 {pos} {int(arity) + len(roots)}")
    path.write_bytes(("\n".join(events) + "\n\n" + "\n".join(words) + "\n\n" + stream + " ".join(added) + "\n").encode())
