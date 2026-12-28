package kotlin.samples

public expect fun Int.twicePlus(y: Int = 5): Int
public expect val Int.squared: Int

public inline fun <T> T.twice(block: (T) -> T): T = block(block(this))
public inline fun <T, R> T.applyOnce(block: T.() -> R): R = block()
public fun <T : Any> T?.orValue(value: T): T = this ?: value

public fun sumThese(vararg xs: Int): Int {
    var total = 0
    for (item in xs) total += item
    return total
}
