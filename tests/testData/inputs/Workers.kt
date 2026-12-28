@file:OptIn(kzig.ExperimentalWorkers::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
package workers
import kzig.*
import kotlin.concurrent.atomics.*

data class Parameters(val first: Int, val count: Int)
class Local(val number: Int)
class Total(val count: AtomicInt)
external fun record_worker(i: Int)

@CExport
fun worker_sum(base: Int): Int {
    val owner = GlobalMemory { Total(AtomicInt(0)) }
    val root = GlobalMemory.root(owner)
    val key = GlobalMemory.token(root)
    val opts = Parameters(base, 4)
    try {
        val result = parallelInt(opts.count) { index ->
            val shared = GlobalMemory.open<Total>(key).value
            val cell = Local(opts.first + index)
            if (index % 2 == 0) GlobalGC.collect()
            LocalGC.collect()
            shared.count += cell.number
            cell.number
        }
        if (result.size != 4) return -1
        for (i in 0 until result.size) if (result[i] != base + i) return -2
        val actual = owner.count.load()
        if (actual != result.sum()) return -3
        return actual
    } finally {
        GlobalMemory.release(root)
    }
}

@CExport
fun worker_failure(): Int {
    return try {
        parallelInt(5) { i ->
            try {
                if (i == 1 || i == 3) throw IllegalArgumentException("worker-$i")
                i
            } finally {
                record_worker(i)
            }
        }
        -1
    } catch (problem: IllegalArgumentException) {
        LocalGC.collect()
        if (problem.message == "worker-1") 42 else -2
    }
}

@CExport
fun worker_start(n: Int): Int = parallelInt(n) { i ->
    record_worker(i)
    i
}.size

@CExport fun worker_cleanup() = GlobalGC.collect()

@CExport
fun worker_uncaught(n: Int) = parallelInt(3) { i ->
    if (i == n) throw IllegalStateException("worker-$i")
    i
}.sum()
