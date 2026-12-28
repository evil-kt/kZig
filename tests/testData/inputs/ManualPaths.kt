package paths

import kzig.*

private fun done(h: SelfHostMemoryRef<Int>) { SelfHostMemory.free(h) }

@CExport
fun branch_release(n: Int): Int {
    val a = SelfHostMemory.alloc(n)
    val b = a
    if (n < 0) {
        done(b)
        return -1
    }
    val result = a.value
    if (n == 0) SelfHostMemory.free(a) else done(b)
    return result + 2
}

@CExport
fun replace_handle(n: Int): Int {
    var a = SelfHostMemory.alloc(n)
    val copy = a.value
    SelfHostMemory.free(a)
    a = SelfHostMemory.alloc(copy + 2)
    val answer = a.value
    done(a)
    return answer
}

@CExport
fun loop_release(n: Int): Int {
    var result = 0
    for (i in 0 until n) {
        val value = SelfHostMemory.alloc(i)
        result += value.value
        done(value)
    }
    return result
}
