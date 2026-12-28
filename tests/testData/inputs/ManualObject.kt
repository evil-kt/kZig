package own
import kzig.*

class Counter(n: Int) {
    var total = n
    fun add(delta: Int) { total += delta }
}

private fun make(n: Int) = SelfHostMemory.alloc(Counter(n))

@CExport
fun manual_class(n: Int): Int {
    val owner = make(n)
    val alias = owner
    val before = owner.value
    val result = arena(strict = true) {
        alias.add(2)
        alias.total
    }
    val ok = before === owner.value && before.total == result
    SelfHostMemory.free(alias)
    return if (ok) result else -1
}
