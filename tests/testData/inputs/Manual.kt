package manual
import kzig.*

class Owner(val handle: SelfHostMemoryRef<Int>)

private fun acquire(n: Int): SelfHostMemoryRef<Int> {
    val handle = SelfHostMemory.alloc(n)
    return Owner(handle).handle
}

@CExport
fun retained(n: Int): Int {
    val h = acquire(n)
    LocalGC.collect()
    val alias = h
    alias.value += 2
    val value = h.value
    SelfHostMemory.free(alias)
    return value
}

@CExport
fun dropped(): Int {
    SelfHostMemory.alloc(1)
    LocalGC.collect()
    return 42
}

@CExport
fun partial(): Int {
    val a = SelfHostMemory.alloc(40)
    try {
        val b = SelfHostMemory.alloc(2)
        val result = a.value + b.value
        SelfHostMemory.free(b)
        return result
    } finally {
        SelfHostMemory.free(a)
    }
}
