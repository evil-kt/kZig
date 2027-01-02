package demo.calls

import kzig.AllowAnyBound
import kzig.Erased

var steps = 0
private fun record(n: Int): Int {
    steps = steps * 10 + n
    return n
}

class Counter private constructor(val base: Int, val tag: Int) {
    var value = base + record(2)
    init { value += record(3) }
    constructor(x: Int) : this(x, record(1)) { value += record(4) }
    constructor(big: Boolean) : this(if (big) 28 else 0) { add(record(5)) }
    constructor(x: Int, plus: Boolean) : this(x) { if (plus) increment() }
    private fun increment() { value++ }
    fun add(n: Int): Int { value += n; return value }
    fun add(up: Boolean): Int = add(if (up) 1 else -1)
    fun sum(): Int = value
    fun sum(n: Int, m: Int) = value + n + m
}

class Named(val x: Int, val y: Int = x + 1) {
    constructor() : this(y = record(1), x = record(2))
    constructor(positive: Boolean) : this(if (positive) 41 else 0)
}

class Root {
    val seed: Int
    var value = 1
    constructor(n: Int) {
        val adjusted = n + 1
        seed = adjusted
        if (n < 0) return
        increment(adjusted)
    }
    constructor(skip: Boolean): this(if (skip) -1 else 40) {
        if (skip) increment(41)
    }
    private fun increment(n: Int) { value += n }
}

class Branch {
    val base: Int
    val offset: Int
    var result = 0
    init { base = 40 }
    constructor(flag: Boolean) {
        if (flag) offset = 2 else offset = 0
        update()
    }
    private fun update() { result = base + offset }
}

class Secondary {
    val value: Int
    constructor(n: Int) { value = n }
    constructor(n: Int, m: Int) : this(n + m)
    constructor() : this(42)
}

fun specific(n: Int) = n + 1
fun <@Erased @AllowAnyBound T> specific(n: T): T = n

fun select(n: Int): Int = n + 1
fun select(n: Long): Long = n + 2
fun select(n: Double): Double = n + 3
fun select(n: Boolean): Int = if (n) 42 else 0
fun length(n: Int) = n
fun length(n: Int, m: Int) = n + m
fun fromKotlin(n: Int) = Counter(n).value
fun createCounter(n: Int) = Counter(n)

data class ValueCell<@Erased @AllowAnyBound T>(var item: T)

interface Sized { fun size(): Int }
class SizedBox(val n: Int) : Sized {
    override fun size() = n
}
fun <@Erased T : Sized> measured(x: T) = x.size()

class Cell<@Erased @AllowAnyBound T>(var value: T) {
    fun replace(next: T): T {
        val prior = value
        value = next
        return prior
    }
    fun <@Erased @AllowAnyBound R> relay(x: R): R = x
}

fun <@Erased @AllowAnyBound T> echo(x: T): T = x
fun <@Erased @AllowAnyBound T> maybe(x: T?): T? = x
fun <@Erased @AllowAnyBound T> tagged(x: T, n: Int): T = x
fun <@Erased @AllowAnyBound T> tagged(x: T, ok: Boolean): T = x
fun <@Erased @AllowAnyBound T, @kzig.Specialized @AllowAnyBound U> head(x: T, y: U): T = x
fun withDefault(n: Int, extra: Int = n + 2) = n + extra
fun withDefault(ok: Boolean) = if (ok) 42 else -1
fun choose(n: Int) = n + 1
fun choose(n: Int?) = n ?: 42
fun ambiguous(n: Short) = n.toInt()
fun ambiguous(n: Byte) = n.toInt()

class Scale(val value: Int) {
    constructor(x: Int, extra: Int = 3) : this(x + extra)
    constructor(negative: Boolean, n: Int = 42) : this(if (negative) -n else n)
}
fun readCell(c: Cell<Int>): Int = c.value
fun newCell(n: Int) = Cell(n)
fun kotlinErased(n: Int): Int {
    val cell = Cell(echo(n))
    return cell.replace(0)
}
