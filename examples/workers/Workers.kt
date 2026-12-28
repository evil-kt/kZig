@file:OptIn(kzig.ExperimentalWorkers::class)
import kzig.*

data class Input(val first: Int, val stride: Int)
class Item(val value: Int)

fun main() {
    val input = Input(9, 1)
    val numbers = parallelInt(4) { index ->
        val item = Item(input.first + input.stride * index)
        LocalGC.collect()
        item.value
    }
    for (n in numbers) println(n)
    println("sum = ${numbers.sum()}")
}
