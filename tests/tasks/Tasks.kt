package tasks

import kzig.*
import kzig.experimental.*

class Box(val value: Int)
@Isolated external fun record(step: Int)

@CExport
fun alternate(seed: Int): Int {
    val first = task {
        try {
            val before = Box(seed)
            record(1)
            yieldNow()
            val added = Box(1)
            record(3)
            yieldNow()
            before.value + added.value
        } finally { record(6) }
    }
    val second = task {
        try {
            val state = Box(1)
            record(2)
            yieldNow()
            record(4)
            state.value
        } finally { record(5) }
    }
    if (first.resume() || second.resume()) return -1
    LocalGC.collect()
    if (LocalGC.live() != 2 || first.resume()) return -2
    LocalGC.collect()
    if (LocalGC.live() != 3 || !second.resume()) return -3
    LocalGC.collect()
    if (LocalGC.live() != 2 || !first.resume()) return -4
    LocalGC.collect()
    if (LocalGC.live() != 0) return -5
    return first.result() + second.result()
}

@CExport
fun cancel_oldest(): Int {
    val first = task {
        try {
            val value = Box(20)
            yieldNow()
            value.value
        } finally { record(1) }
    }
    val second = task {
        try {
            val value = Box(42)
            yieldNow()
            value.value
        } finally { record(2) }
    }
    first.resume()
    second.resume()
    if (!first.cancel() || first.cancel()) return -1
    LocalGC.collect()
    if (LocalGC.live() != 1 || !second.resume()) return -2
    return second.result()
}

@CExport
fun abandon(): Int {
    val job = task {
        try {
            record(1)
            yieldNow()
            99
        } finally { record(2) }
    }
    job.resume()
    return 42
}

@CExport
fun error_after_yield(input: Int): Int {
    val task = task {
        try {
            yieldNow()
            if (input < 0) throw IllegalStateException("negative")
            42 / input
        } finally { record(7) }
    }
    task.resume()
    return try {
        task.resume()
        task.result()
    } catch (e: IllegalStateException) {
        -5
    } catch (e: ArithmeticException) {
        -6
    }
}

@CExport
fun unstarted(): Int {
    val job = task {
        try { yieldNow(); 42 } finally { record(9) }
    }
    if (!job.cancel()) return -1
    return try { job.result() } catch (e: IllegalStateException) { 42 }
}

@CExport
fun mutable_frame(n: Int): Int {
    val job = task {
        var sum = n
        yieldNow()
        sum += 1
        yieldNow()
        sum + 1
    }
    while (!job.resume()) LocalGC.collect()
    return job.result()
}
