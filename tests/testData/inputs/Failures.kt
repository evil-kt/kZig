package exits

import kzig.*

@CExport
fun override_ok(x: Int): Int {
    try { return x } finally { return 42 }
}

@CExport
fun override_bad(x: Int): Int {
    try { return x } finally { throw IllegalStateException() }
}

@CExport
fun negative(n: Int): Int = try { IntArray(n).size } catch (e: NegativeArraySizeException) { -42 }

@CExport
fun empty_first(): Int = try { emptyList<Int>().first() } catch (e: NoSuchElementException) { -42 }

@CExport
fun empty_last(): Int = try { emptyList<Int>().last() } catch (e: NoSuchElementException) { -42 }

@CExport
fun bad_capacity(n: Int): Int = try { ArrayList<Int>(n).size } catch (e: IllegalArgumentException) { -42 }

@CExport
fun nested_cleanup(n: Int): Int {
    var code = 1
    try {
        try {
            code = code * 10 + 2
            if (n == 0) throw IllegalArgumentException()
        } finally {
            code = code * 10 + 3
        }
    } catch (e: RuntimeException) {
        code = code * 10 + 4
    } finally {
        code = code * 10 + 5
    }
    return code
}
