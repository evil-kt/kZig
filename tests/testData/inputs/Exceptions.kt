package errors

import kzig.*

class Fault : RuntimeException()
class Item(val n: Int)

private fun compute(n: Int): Int {
    if (n < 0) throw IllegalArgumentException("negative")
    if (n == 0) throw Fault()
    return 42 / n
}

@NoThrow @NoBlock @NoShared @CExport
fun choose(n: Int): Int {
    var cleaned = 0
    val v = try {
        compute(n)
    } catch (e: Fault) {
        42
    } catch (e: RuntimeException) {
        -1
    } finally {
        cleaned++
    }
    return v + cleaned
}

@CExport
fun override_result(n: Int): Int {
    try {
        if (n == 1) return 12
        throw IllegalStateException()
    } finally {
        if (n == 2) return 42
    }
}

@CExport
fun rethrow(): Int {
    val original = Fault()
    return try {
        try {
            throw original
        } catch (e: RuntimeException) {
            throw e
        }
    } catch (same: Throwable) {
        if (same === original && same is Fault) 42 else -1
    }
}

@CExport
fun arena_failure(n: Int): Int {
    val result = try {
        arena {
            val p = Item(compute(n))
            ArenaComplete(p)
        }.complete { tmp ->
            if (n == 1) throw IllegalStateException()
            tmp.n
        }
    } catch (e: Fault) {
        -2
    } catch (e: IllegalStateException) {
        -3
    }
    return result
}

@CExport
fun exhausted(n: Int): Int {
    return try {
        arena(strict = true, capacity = 1) { Item(n).n }
    } catch (e: OutOfMemoryError) {
        42
    }
}

@CExport
fun arithmetic(n: Int): Int = try { 42 / n } catch (e: ArithmeticException) { -7 }

@CExport
fun bounds(n: Int): Int = try { intArrayOf(42)[n] } catch (e: IndexOutOfBoundsException) { -8 }

@CExport
fun loop_cleanup(): Int {
    var total = 0
    for (i in 1..4) {
        try {
            if (i == 1) continue
            if (i == 3) break
            total += i
        } finally {
            total += 10
        }
    }
    return total
}

private fun failWith(n: Int) {
    throw IllegalArgumentException("payload $n")
}

@CExport
fun exception_message(n: Int): Int {
    return try {
        try {
            failWith(n)
        } finally {
            LocalGC.collect()
            Item(n)
            LocalGC.collect()
        }
        -1
    } catch (ex: Throwable) {
        LocalGC.collect()
        val expected = "payload $n"
        if (ex.message == expected) 42 else -2
    }
}

@CExport
fun terminal_arena(): Int = try {
    arena { throw IllegalArgumentException("safe") }
} catch (e: Exception) { 42 }

@CExport
fun terminal_strict(): Int = try {
    arena(strict = true) { throw IllegalStateException() }
} catch (e: Exception) { 42 }

@CExport
fun terminal_uncaught(): Int = arena { throw RuntimeException() }
