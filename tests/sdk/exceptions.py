"""Exercise the actual Core assertion overloads against Kotlin/JVM with assertions enabled."""
import csv
from probes import exercise as compare
from run import ROOT, check


CASES = {
    "assert_default": """
try { assert(n > 1) }
catch (e: Exception) { return -7 }
catch (e: Error) { return if (e is AssertionError) e.message?.hashCode() ?: -1 else -2 }
return n
""",
    "assert_lazy": """
var evaluations = 0
var messages = 0
var result = 0
try {
    assert(++evaluations == n) { messages++; "bad $n" }
} catch (e: AssertionError) {
    result = e.message?.hashCode() ?: -8
} finally {
    result += 10 * evaluations + messages
}
return result
""",
    "assert_value": """
try { assert(n > 2) { n + 3 } }
catch (e: AssertionError) { return e.message?.hashCode() ?: -1 }
return n
""",
    "assert_throwing": """
try { assert(n > 0) { if (n < 0) throw IllegalStateException("callback") else "zero" } }
catch (e: AssertionError) { return 2 }
catch (e: IllegalStateException) { return 3 }
return 1
""",
    "assert_rethrow": """
val original = AssertionError("explicit")
try {
    try { throw original } catch (e: Error) { throw e }
} catch (e: Throwable) {
    return if (e === original && e is AssertionError) n else -1
}
""",
    "runtime_types": """
try {
    if (n < 0) throw ConcurrentModificationException("changed")
    throw UninitializedPropertyAccessException("unset")
} catch (e: RuntimeException) {
    return if (e is ConcurrentModificationException) 1
        else if (e is UninitializedPropertyAccessException) 2 else -1
}
""",
    "cause_chain": """
val original = IllegalArgumentException("root $n")
val wrapped = Wrapped("middle", original)
try {
    try { throw IllegalStateException("outer", wrapped) }
    finally { LocalGC.collect() }
} catch (e: Throwable) {
    LocalGC.collect()
    if (e.cause !== wrapped || e.cause?.cause !== original || e.cause?.cause?.cause != null) return -1
    if (e.cause !is Wrapped || e.cause?.cause !is IllegalArgumentException) return -2
    return e.cause?.cause?.message?.hashCode() ?: -3
}
""",
    "cause_only": """
val root: Throwable? = if (n > 0) Wrapped("failure", null) else null
val e = RuntimeException(root)
if (e.cause !== root) return -1
if (root == null) return if (e.message == null) 1 else -2
return if (e.message == root.toString()) 2 else -3
""",
    "cause_order": """
var i = n
val problem = Exception("outer " + (++i), IllegalStateException("inner " + (++i)))
val m = problem.message ?: return 0
val c = problem.cause?.message ?: return 1
return i + m.hashCode() + c.hashCode()
""",
    "cause_cast": """
val inner: Throwable? = if (n > 0) IllegalArgumentException("a") else if (n < 0) Error("b") else null
val wrapper = Exception(null, inner)
val asError = wrapper.cause as? Error
if (asError != null) return if (asError === inner) 1 else -1
return try {
    val cause = wrapper.cause as RuntimeException?
    if (cause == null) 2 else if (cause === inner) 3 else -2
} catch (e: ClassCastException) { -3 }
""",
    "cause_rethrow": """
val root = IllegalArgumentException("source")
val failure = AssertionError("outer", root)
try {
    throw failure.cause!!
} catch (e: Throwable) {
    return if (e === root && e is IllegalArgumentException) n else -5
}
""",
    "cause_lazy": """
val root = IllegalStateException("why")
try { assert(n > 0) { root } }
catch (e: AssertionError) { return if (e.cause === root) 1 else -1 }
return n
""",
    "cause_erased": """
val original = IllegalStateException("raw")
val parent: Throwable = original
val a: Any = parent
val b: Any = original
if (a !== b || a !is IllegalStateException || b is Error) return -1
val wrapper = AssertionError(b)
LocalGC.collect()
if (wrapper.cause !== original || wrapper.message != original.toString()) return -2
val text: Any = "detail"
val other = AssertionError(text)
return if (other.cause == null && other.message == "detail") n else -3
""",
    "cause_alias": """
val root: Throwable? = if (n > 0) Error("tag") else null
val wrapper = AssertionError(root)
return if (wrapper.cause === root) n else -1
""",
    "cause_smart": """
val t = IllegalStateException("outer", if (n > 0) IllegalArgumentException("leaf") else Error())
val parent = t.cause
if (parent is IllegalArgumentException) return describe(parent)
return try {
    (parent as RuntimeException).message?.length ?: -1
} catch (e: ClassCastException) { 2 }
""",
    "cause_deep": """
var e: Throwable = Error("end")
val length = if (n > 0) 32 + n else 0
for (i in 0 until length) e = RuntimeException("next", e)
LocalGC.collect()
var count = 0
while (e.cause != null) { e = e.cause!!; count++ }
return if (e is Error) count else -1
""",
}


def constructors():
    # Derive every overload from the pinned inventory, including members on
    # compiler-provided types which have no separate function in the KLIB.
    args = {"": "", "String?": '"text"', "Any?": "n", "Throwable?": "origin",
            "String?,Throwable?": '"text", origin'}
    methods = {}
    fields = set()
    with (ROOT / "sdk/core/upstream/throwables.tsv").open(encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream, delimiter="\t"):
            if row["kind"] == "val":
                fields.add(row["signature"])
                continue
            owner, params = row["owner"], row["parameters"]
            check(row["kind"] == "constructor" and params in args, row)
            key = "ctor_" + row["id"] + "_" + row["upstream_line"]
            check(key not in methods, key)
            cause = "origin" if "Throwable?" in params else "null"
            message = {"": "null", "Any?": "n.toString()", "Throwable?": "origin.toString()"}.get(params, '"text"')
            methods[key] = f"""
val origin = Wrapped("root", null)
val problem: Throwable = {owner}({args[params]})
if (problem.cause !== {cause}) return -1
if (problem.message != {message}) return -2
try {{ throw problem }} catch (caught: {owner}) {{ return if (caught === problem) 42 else -3 }}
"""
    check(fields == {"val Throwable.message: String?", "val Throwable.cause: Throwable?"}, fields)
    check(len(methods) == 57, "unexpected exception constructor inventory")
    return methods


def exercise(klib=None, modes=("Debug", "ReleaseFast")):
    return compare("exceptions", {**CASES, **constructors()}, klib=klib, modes=modes, assertions=True,
                   support="""class Wrapped(s: String, cause: Throwable?) : RuntimeException(s, cause)
private fun describe(e: IllegalArgumentException): Int = e.message?.length ?: 0""",
                   jvm_prelude="object LocalGC { fun collect(): Int = 0 }",
                   flags=("--gc-stress", "--stack-traces"),
                   required=["kotlin.assert(kotlin.Boolean)", "kotlin.assert(kotlin.Boolean,kotlin.Function0<kotlin.Any>)"])
