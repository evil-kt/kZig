package demo.api

import kzig.AllowAnyBound

const val VERSION = 3
var bias = 1
val extra: Int get() = bias + VERSION
fun applyBias(x: Int): Int {
    bias += 1
    return x + extra
}

class Counter(seed: Int = 40) {
    private val start = seed
    var value = seed + 1
    val initial = seed
    var edits = 0
        private set
    var doubled: Int
        get() = value * 2
        set(n) {
            value = n / 2
            edits++
        }
    var limit: Int = 0
        get() = field + 1
        set(n) { field = if (n < 0) 0 else n }
    init { value += 1 }
    fun increment() { value++ }
    fun add(n: Int): Int {
        value += n
        return value
    }
    fun reset() { value = start }
    fun self(): Counter = this
    fun <@AllowAnyBound T> echo(x: T): T = x
    private fun secret() = start
}

class Series(val a: Int = 40, val b: Int = a + 2)
class Locked private constructor(val n: Int)
data class State(var count: Int, val owner: Counter) {
    fun inc() { count++ }
}
class Bounded<@AllowAnyBound @kzig.LowerBound(Int::class) T>(val value: T)
class Maybe(var number: Int? = null, var owner: Counter? = null, var title: String? = null)
fun title(): String = "Kotlin"
fun length(s: String) = s.length
fun next(n: Int?): Int? = if (n == null) null else n + 1
data class Secret(private val n: Int) {
    fun reveal(): Int = n
}

data class Point(var x: Int, val y: Int) {
    fun total() = x + y
    fun shift(dx: Int) { x += dx }
}

class Box<@AllowAnyBound T>(var value: T) {
    fun replace(next: T): T {
        val old = value
        value = next
        return old
    }
}

fun <@AllowAnyBound T> choose(a: T, b: T, right: Boolean): T = if (right) b else a
fun <@AllowAnyBound A, @AllowAnyBound B> first(a: A, b: B): A = a

fun readCounter(c: Counter) = c.value
fun divide(x: Int, y: Int) = x / y
fun update(c: Counter, n: Int): Int {
    c.doubled = n
    return c.doubled
}
fun <@AllowAnyBound T> wrap(n: T) = Box(n)
