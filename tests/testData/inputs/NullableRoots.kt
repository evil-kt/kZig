package optional
import kzig.*

class Node(val x: Int)
data class Payload(val owner: Node, val name: String?)
class Holder(var slot: Payload?)

private fun create(n: Int): Holder = Holder(Payload(Node(n), "node-$n"))

private fun drop(h: Holder): Int {
    LocalGC.collect()
    val old = h.slot ?: return -1
    val result = old.owner.x + (old.name?.length ?: 0)
    h.slot = null
    return result
}

@CExport
fun nullable_gc(): Int {
    val h = create(35)
    val answer = drop(h)
    LocalGC.collect()
    if (LocalGC.live() != 1 || h.slot != null) return -1
    val items = arrayOfNulls<Payload>(4)
    items[2] = Payload(Node(42), "hi")
    LocalGC.collect()
    if (items[2]?.owner?.x != 42 || items[1] != null) return -2
    if (h.slot != null) return -3
    return answer
}

@CExport
fun nullable_shared(): Int {
    val h = GlobalMemory { Holder(Payload(Node(42), null)) }
    val root = GlobalMemory.root(h)
    GlobalGC.collect()
    val first = root.slot?.owner?.x ?: -1
    root.slot = null
    if (h.slot != null || !GlobalMemory.release(root)) return -2
    return first
}

@CExport
fun parse_error(n: Int): Int {
    return if (n > 0) "2147483648".toInt() else "22".toInt(n)
}
