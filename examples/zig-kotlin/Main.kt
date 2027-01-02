package demo.math

import kzig.AllowAnyBound
import zig.native.bridge.runCounter

class Counter(var value: Int) {
    fun increment() { value++ }
}

class Box<@AllowAnyBound T>(val item: T)

fun <@AllowAnyBound T> choose(left: T, right: T, useRight: Boolean): T =
    if (useRight) right else left

fun main() {
    println(runCounter().getOrThrow())
}
