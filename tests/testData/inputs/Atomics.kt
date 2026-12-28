@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
package sync
import kotlin.concurrent.atomics.*
import kzig.*

class Stats(val count: AtomicInt, val sum: AtomicLong, val won: AtomicBoolean)

@CExport
fun atomic_create(): Long {
    val state = GlobalMemory { Stats(AtomicInt(0), AtomicLong(0), AtomicBoolean(false)) }
    return GlobalMemory.token(GlobalMemory.root(state))
}

@CExport
fun atomic_work(key: Long, n: Int): Int {
    val state = GlobalMemory.open<Stats>(key).value
    val elected = state.won.compareAndSet(false, true)
    for (i in 0 until n) {
        val before = state.count.fetchAndIncrement()
        state.sum += before.toLong()
    }
    return if (elected) 1 else 0
}

@CExport
fun atomic_result(key: Long, expected: Int): Int {
    val handle = GlobalMemory.open<Stats>(key)
    val stats = handle.value
    if (!stats.won.load() || !stats.won.exchange(false)) return -1
    if (stats.count.load() != expected) return -2
    if (stats.sum.load() != expected.toLong() * (expected.toLong() - 1L) / 2L) return -3
    return if (GlobalMemory.release(handle)) 42 else -4
}

@CExport fun atomic_collect() = GlobalGC.collect()

@CExport
fun atomic_ops(n: Int): Int {
    val x = AtomicInt(n)
    if (x.compareAndExchange(-1, 2) != n || x.load() != n) return -1
    if (x.compareAndExchange(n, 1) != n || x.load() != 1) return -2
    if (x.exchange(2) != 1 || x.fetchAndAdd(4) != 2) return -3
    if (x.addAndFetch(1) != 7 || x.incrementAndFetch() != 8) return -4
    if (x.fetchAndDecrement() != 8 || x.decrementAndFetch() != 6) return -5
    x += 7
    x -= 5
    if (x.load() != 8) return -6
    x.store(Int.MAX_VALUE)
    if (x.incrementAndFetch() != Int.MIN_VALUE) return -7
    val long = AtomicLong(Long.MIN_VALUE)
    if (long.decrementAndFetch() != Long.MAX_VALUE) return -8
    val prepared = SelfHostMemory.alloc(AtomicInt(n))
    val answer = arena(strict = true) { prepared.value.addAndFetch(2) }
    SelfHostMemory.free(prepared)
    return answer
}
