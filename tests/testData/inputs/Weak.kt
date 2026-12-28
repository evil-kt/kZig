@file:OptIn(kzig.ExperimentalWeakRoots::class)
package weak
import kzig.*

class Item(val n: Int, var next: Item? = null)
class Wrong(val n: Int)

@CExport
fun make_weak(n: Int): Long {
    val item = GlobalMemory { Item(n) }
    item.next = item
    return GlobalMemory.weak(item)
}

@CExport
fun weak_value(key: Long): Int {
    val value = GlobalMemory.openWeak<Item>(key) ?: return -1
    LocalGC.collect()
    GlobalGC.collect()
    return if (value.next === value) value.n else -2
}

@CExport
fun weak_wrong(key: Long) = GlobalMemory.openWeak<Wrong>(key)?.n ?: -1

@CExport fun forget_weak(key: Long) = GlobalMemory.releaseWeak(key)
@CExport fun weak_collect() = GlobalGC.collect()
