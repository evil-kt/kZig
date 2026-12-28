package transfer
import kzig.*

data class Point(val x: Int)
class Caption(val name: String)
class Wrapper(val any: Any)

private fun label(n: Int): String {
    val owner = GlobalMemory { Caption("n=$n") }
    val handle = GlobalMemory.root(owner)
    val result = handle.name
    GlobalMemory.release(handle)
    return result
}

private fun value(n: Int): Any {
    val owner = GlobalMemory { Wrapper(Point(n)) }
    val handle = GlobalMemory.root(owner)
    val result = handle.any
    GlobalMemory.release(handle)
    return result
}

@CExport
fun literal(): Int {
    val owner = GlobalMemory { Caption("permanent") }
    val token = GlobalMemory.root(owner)
    val n = token.name.length
    GlobalMemory.release(token)
    return n
}

@CExport
fun transfer_text(): Int {
    val text = label(42)
    LocalGC.collect()
    GlobalGC.collect()
    if (GlobalGC.live() != 1) return -1
    return if (text == "n=42") 42 else -2
}

@CExport
fun transfer_box(): Int {
    val any = value(42)
    LocalGC.collect()
    GlobalGC.collect()
    if (GlobalGC.live() != 1) return -1
    return (any as Point).x
}

@CExport fun clean() = GlobalGC.collect()

class PairOfInts(val padding: Int, var second: Int)

private fun onlyField(n: Int): Ref<Int> {
    val owner = GlobalMemory { PairOfInts(0, n) }
    val handle = GlobalMemory.root(owner)
    val result = Ref(owner.second)
    GlobalMemory.release(handle)
    return result
}

@CExport
fun transfer_field(): Int {
    val field = onlyField(41)
    LocalGC.collect()
    GlobalGC.collect()
    if (GlobalGC.live() != 1) return -1
    field.value++
    return field.value
}

private fun evenSubset(n: Int): ArrayList<PairOfInts> {
    val items = GlobalMemory { Array(n) { PairOfInts(it, it) } }
    val keep = ArrayList<PairOfInts>(n / 2)
    for (i in 0 until n) if (i % 2 == 0) keep.add(items[i])
    return keep
}

@CExport
fun rebuild_many(n: Int): Int {
    val keep = evenSubset(n)
    LocalGC.collect()
    GlobalGC.collect()
    if (GlobalGC.live() != keep.size) return -1
    var expected = 0
    for (item in keep) {
        if (item.second != expected) return -2
        expected += 2
    }
    return expected
}
