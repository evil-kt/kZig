"""Text search on UTF-16 code units, matches at boundaries and controlled size failure."""
from arrays import combine
from probes import exercise as compare


def cases():
    result={}
    before = [
        """val s = when {
    n < -4 -> ""
    n < 0 -> "aaaA"
    n == 0 -> "Ab.éaB"
    n == 1 -> "a😀X\\u0000a"
    n == 2 -> "  iΘ\\u00a0"
    n == 3 -> "\\u2002aäА"
    else -> "a.A.a"
}""",
        "val view:CharSequence = s",
        'val q = if (n%2==0) "" else "a"',
    ]
    for backwards in [False,True]:
        name="lastIndexOf" if backwards else "indexOf"
        result[name]=combine(before,[
            f"s.{name}({term}, n, {insensitive})" for term in ["'a'","'A'",'q','"aB"','"😀"','""']
            for insensitive in ["false","true"]
        ]+[f"view.{name}Any(charArrayOf('a','x'),n,true)",f"s.{name}Any(charArrayOf('.'))",
           f"view.{name}Any(charArrayOf())"])
    result["around"]=combine(before,[
        "s.contains('A',true)", "s.contains(q)", "view.contains(q,true)",
        's.removePrefix("a")', 's.removeSuffix("a")', 's.removeSurrounding("a")',
        's.removeSurrounding("a","A")', 'view.removePrefix("a")','view.removeSuffix("a")',
        'view.removeSurrounding("a")','view.removeSurrounding("a","A")',
    ]+[f"s.{fn}({arg})" for fn in ("substringBefore","substringAfter","substringBeforeLast","substringAfterLast")
       for arg in ("'a'",'q')])
    result["trim"]=combine(before,[f"{target}.{method}{args}" for target in ["s","view"]
        for method in ["trim","trimStart","trimEnd"] for args in ["()","('a','A')"," { it=='a' }"]])
    result["replace"]=combine(before, [
        f"s.{fn}({arg}, {ignore})" for fn in ["replace","replaceFirst"] for arg in [
            "'a', 'x'",'"aa", "T"','q, "XYZ"','"", ""','"A",""','"a","a"'
        ] for ignore in ["false","true"]
    ]+["s.repeat(n and 3)","try { s.repeat(-1).length } catch(e:IllegalArgumentException){ 1 }"])
    result["nullable"]=combine(before+[
        'val a:CharSequence?=if(n==0) null else s',
        'val b:CharSequence?=if(n<0) null else "AAAA"',
        'val t:String?=if(n<0) null else if(n==0)"true" else if(n==1)"TRUE" else "false"'
    ], [
        "a.contentEquals(b)", "a.contentEquals(a,true)", "a.contentEquals(b,true)",
        "a.contentEquals(b,false)", "t.toBoolean()", "t?.toBooleanStrictOrNull() ?: false",
        'try { (t ?: "bad").toBooleanStrict() } catch(e:IllegalArgumentException){ true }'
    ])
    return result


def exercise(klib=None,modes=("Debug","ReleaseFast")):
    return compare("search",cases(),klib=klib,modes=modes,required=["nativeIndexOf","nativeLastIndexOf",
        "text.trim", "text.replace", "text.substringAfter", "class kotlin.OutOfMemoryError"])
