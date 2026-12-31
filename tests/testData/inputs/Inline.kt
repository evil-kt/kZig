class Log(var events: Int = 0) {
    fun mark(n: Int): Int {
        events = events * 10 + n
        return n
    }
}

private inline fun <@kzig.AllowAnyBound T> twice(seed: T, transform: (T) -> T) = transform(transform(seed))
private inline fun <@kzig.AllowAnyBound T> relay(seed: T, action: (T) -> T) = twice(seed, action)
private inline fun add(a: Int, b: Int = a + 1, combine: (Int, Int) -> Int) = combine(a, b)
private inline fun cross(x: Int, crossinline action: (Int) -> Int) = twice(x) { action(it) }
private inline fun <@kzig.AllowAnyBound T, @kzig.AllowAnyBound R> T.guarded(log: Log, action: T.() -> R): R {
    log.mark(1)
    try {
        return action()
    } finally {
        log.mark(9)
    }
}
private inline fun <@kzig.AllowAnyBound reified T> select(x: Any, action: (T) -> Int): Int = if (x is T) action(x) else -1
private inline fun defaults(x: Int, action: (Int) -> Int = { it + 2 }): Int = action(x)

private inline fun selected(items: List<Int>, test: (Int) -> Boolean): Int {
    val count = items.count(test)
    return if (items.none(test)) count else count + items.filter(test).sum()
}

private inline fun <@kzig.AllowAnyBound T, @kzig.AllowAnyBound R> applyOnce(value: T, run: (T) -> R) = value.let(run)
private inline fun <@kzig.AllowAnyBound T, @kzig.AllowAnyBound R> all(items: List<T>, f: (T) -> R) = items.map(f)

private inline fun <@kzig.AllowAnyBound T> pick(x: T, ok: (T) -> Boolean): T? = if (ok(x)) x else null

private fun early(log: Log, n: Int): Int {
    return 40.guarded(log) {
        log.mark(2)
        if (n < 0) return 42
        if (n == 0) throw IllegalArgumentException("early")
        this + n
    }
}

fun main() {
    val side = Log()
    var delta = 0
    val result = relay(side.mark(2)) { x ->
        delta++
        side.mark(3)
        x + delta
    }
    println("$result ${side.events} $delta")
    println(twice(1) { a -> twice(a + 1) { b -> b + a } })
    println(cross(2) { it * 3 })
    val sum = add(b = side.mark(4), a = side.mark(5)) { a, b -> a * 10 + b }
    println("$sum ${side.events}")
    println(add(20) { a, b -> a + b })
    println(defaults(40))
    for (i in -1..2) {
        val log = Log()
        val value = try { early(log, i) } catch (_: IllegalArgumentException) { -2 }
        println("$i $value ${log.events}")
    }
    val items = listOf(1, 2, 3, 4)
    println(selected(items) { it % 2 == 0 })
    println(selected(items) { it > 40 })
    println(all(items) { it * 2 }.sum())
    println(applyOnce(40) { it + 2 })
    println(pick(42) { it > 10 } ?: -1)
    println(pick("abc") { it.length > 4 } ?: "empty")
    val any: Any = 42
    println(select<Int>(any) { it + 1 })
    println(select<String>(any) { it.length })
}
