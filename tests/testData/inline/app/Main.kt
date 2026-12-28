package client
import kzig.CExport
import api.*

class Item(var n: Int)

@CExport
fun scoped(n: Int): Int {
    return withCell(n) { handle ->
        handle.value++
        if (n == 0) return 42
        if (n < 0) throw IllegalArgumentException()
        foldPair(handle.value, 1) { a, b -> a + b }
    }
}

@CExport
fun nested_inline(n: Int): Int {
    val original = Item(n)
    val answer = isolatedCopy(original) { copy ->
        copy.n += 2
        copy.n
    }
    return if (original.n == n) answer else -1
}
