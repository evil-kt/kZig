package tasks

import kzig.*
import worker.work

@CExport
fun bounded(n: Int) = arena(strict = true, capacity = 16384) { work(n) }

@CExport
fun regional(n: Int) = arena { work(n) }

@CExport
fun managed(n: Int) = LocalMemory { work(n) }

@CExport
fun nested_copy(n: Int): Int {
    val values = arena {
        val buffer = IntArray(3)
        buffer[0] = n
        LocalMemory { buffer.copyOf() }
    }
    LocalGC.collect()
    return values[0] + 2
}
