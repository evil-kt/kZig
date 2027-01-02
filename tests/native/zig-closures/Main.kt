import zig.native.callbacks.*
import zig.types.*

class Counter(var value: Int)

fun accumulate(seed: Int): Int {
    var total = 0
    val box = Counter(seed)
    val cb = zigFunction { x: Int ->
        total += x
        box.value += total
        box.value + seed
    }
    val first = twice(cb, 2)
    val second = once(cb, 3)
    return first + second + total
}

fun nested(depth: Int): Int {
    return once(zigFunction { x ->
        val n = if (depth == 0) x else nested(depth - 1)
        n + depth
    }, 1)
}

fun main() {
    println(accumulate(4))
    println(nested(5))
    val delta = 2
    println(viaC(zigCFunction { x: Int -> x + delta }, 40))
    val plus = zigFunction { x: Int -> x + delta }
    println(plus(40))
    println(once(zigFunction { x ->
        once(zigFunction { y -> x + y + delta }, 20)
    }, 20))
    val items = intArrayOf(40, 31)
    println(once(zigFunction { index -> items[index] + delta }, 0))
    println(once(zigFunction { x -> Counter(x + delta).value }, 40))
    try {
        println(twice(zigFunction { index -> items[index] }, 4))
    } catch (e: IndexOutOfBoundsException) {
        println(17)
    }
}
