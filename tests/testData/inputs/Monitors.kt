package locking
import kzig.*

class Counter(var total: Int)
external fun wait_in_c(key: Long): Int

private fun next(c: Counter) = synchronized(c) { c.total++; c.total }

@CExport
fun monitor_create(): Long {
    val state = GlobalMemory { Counter(0) }
    return GlobalMemory.token(GlobalMemory.root(state))
}

@CExport
fun hold(key: Long): Int {
    val c = GlobalMemory.open<Counter>(key).value
    return synchronized(c) {
        next(c)
        val value = wait_in_c(key)
        if (value == 2) c.total else -1
    }
}

@CExport
fun add_locked(key: Long, n: Int): Int {
    val c = GlobalMemory.open<Counter>(key).value
    var result = 0
    for (i in 0 until n) result = next(c)
    return result
}

@CExport
fun throw_locked(key: Long): Int {
    val c = GlobalMemory.open<Counter>(key).value
    return synchronized(c) {
        LocalGC.collect()
        throw IllegalArgumentException("not added")
    }
}

@CExport
fun return_locked(key: Long): Int {
    val c = GlobalMemory.open<Counter>(key).value
    synchronized(c) { return c.total }
}

@CExport
fun monitor_close(key: Long): Int {
    val h = GlobalMemory.open<Counter>(key)
    val n = h.total
    return if (GlobalMemory.release(h)) n else -1
}

@CExport
fun monitor_collect() = GlobalGC.collect()

@CExport
fun manual_monitor(): Int {
    val h = SelfHostMemory.alloc(Counter(40))
    val result = synchronized(h.value) {
        h.value.total++
        next(h.value)
    }
    SelfHostMemory.free(h)
    return result
}
