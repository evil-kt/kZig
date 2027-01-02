package demo.dispatch

import kzig.AllowAnyBound
import kzig.Erased
import zig.native.bridge.runDemo

class Counter private constructor(var value: Int) {
    constructor(start: Int, add: Int) : this(start + add)
    constructor(enabled: Boolean) : this(if (enabled) 1 else 0)

    fun add(n: Int) { value += n }
    fun add(enabled: Boolean) { if (enabled) value++ }
}

class Cell<@Erased @AllowAnyBound T>(val value: T)

fun main() {
    println(runDemo().getOrThrow())
}
