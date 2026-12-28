package apps
import kzig.*
data class Item(val x: Int)
@CExport fun work(n:Int):Int {
 val items = List(n) { Item(it * 2) }
 val values = items.filter { it.x % 3 != 0 }.map { it.x }
 val arr = IntArray(n) { it + 1 }
 var result = 0
 for (v in values) result += v
 for (item in items) result += item.x
 for (i in arr.indices) result += arr[i]
 val counts = arr.count { it > 3 }
 val score = arr.fold(0) { acc, x -> acc + x }
 values.forEach { result += it }
 return result + values.sum() + items.sumOf { it.x } + counts + score
}
@CExport fun scoped(n: Int): Int {
 val p = Item(n)
 val n = p.let { it.x + 1 }
 return run { val x = n + 2; x }
}
@CExport fun booleans(n:Int): Boolean = (1..n).any { it == 3 } && listOf(n).all { it > 0 }
@CExport fun make(a:Int):Int {
 val out = mutableListOf<Int>()
 out += 42
 return out.first() + out.last() + out[0]
}

external fun observe(n: Int): Int

@CExport
fun unused(): Int {
    val values = listOf(1, 2, 3)
    val flags = values.any() && !values.none() && values.isNotEmpty()
    val count = values.count()
    val duplicate = values.map { 7 }
    val keys = values.mapIndexed { index, x -> index + x }
    if (!flags || duplicate.sum() != 21 || keys.sum() != 9 || count != 3) return -1
    val empty = emptyList<Int>()
    if (empty.any() || !empty.all { false } || !empty.none()) return -2
    return 42
}

@CExport
fun shortCircuit(): Int {
    val a = listOf(1, 2, 3, 4)
    if (!a.any { observe(it) == 2 }) return -1
    if (a.all { observe(it) < 3 }) return -2
    if (!a.none { observe(it) == 5 }) return -3
    return 42
}

@CExport
fun pipeline_stress(n: Int): Int {
    val input = Array(n) { Item(it) }
    val output = input.filterNot { it.x % 2 == 0 }.map { Item(it.x * 2) }
    LocalGC.collect()
    return output.sumOf { it.x }
}
