package demo.lifetime

import kzig.*
import zig.types.*
import zig.native.gates.*

class Counter(var value: Int)

fun create(n: Int) = Counter(n)
fun read(c: Counter) = c.value
fun saveFromNestedCall(c: Counter) { saveNested(c.value) }
fun readAfterDetach(c: Counter) = takeNested() + c.value
fun add(c: Counter, n: Int) { c.value += n }
fun forceCollection(c: Counter): Int {
    LocalGC.collect()
    GlobalGC.collect()
    return c.value
}

fun delayed(c: Counter): ZigClosure<(Int) -> Int> {
    return zigClosure { n: Int ->
        waitForRelease()
        c.value + n
    }
}

fun parked(c: Counter): Int {
    waitForRelease()
    return c.value
}

fun increment(c: Counter): ZigClosure<(Int) -> Int> = zigClosure { n: Int ->
    c.value += n
    c.value
}

fun accumulator(initial: Int): ZigClosure<(Int) -> Int> {
    var count = initial
    return zigClosure { n: Int ->
        count += n
        count
    }
}

fun divide(n: Int): ZigClosure<(Int) -> Int> = zigClosure { d: Int -> n / d }
fun combine(): ZigClosure<(Int, Int) -> Int> = zigClosure { x: Int, y: Int -> x + y }
fun answer(): ZigClosure<() -> Int> = zigClosure { 42 }
