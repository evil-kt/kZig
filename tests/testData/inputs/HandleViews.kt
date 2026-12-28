package handles
import kzig.*

class Node(var n: Int)
private fun readRef(p: Ref<Node>) = p.value.n
private fun readMemory(p: MemoryRef<Node>) = p.value.n
private fun readView(p: ReadOnlyRef<Node>) = p.value.n
private fun nested(p: GlobalMemoryRef<Node>): Int {
    val general: Ref<Node> = p
    return readView(general.readOnly())
}

@CExport
fun handle_views(path: Int, expired: Boolean): Int {
    val h = GlobalMemory.root(GlobalMemory { Node(42) })
    if (expired) GlobalMemory.release(h)
    return try {
        when (path) {
            0 -> readRef(h)
            1 -> readMemory(h)
            2 -> readView(h)
            3 -> nested(h)
            4 -> readRef(Ref(h.value))
            else -> h.value.n
        }
    } finally {
        if (!expired) GlobalMemory.release(h)
    }
}

@CExport fun handle_collect() = GlobalGC.collect()

private fun assign(p: Ref<Node>, value: Node) { p.value = value }

@CExport
fun replace_root(): Int {
    val h = GlobalMemory.root(GlobalMemory { Node(42) })
    val other = GlobalMemory { Node(11) }
    return try {
        assign(h, other)
        -1
    } catch (_: IllegalStateException) {
        h.value.n
    } finally {
        GlobalMemory.release(h)
    }
}

@CExport
fun replace_slot(): Int {
    var item = Node(11)
    assign(Ref(item), Node(42))
    return item.n
}

class PairOfInts(val pad: Int, var n: Int)

private fun borrowInGlobal(): Ref<Int> = GlobalMemory {
    val owner = PairOfInts(1, 40)
    Ref(owner.n)
}

@CExport
fun borrow_after_call(): Int {
    val r = borrowInGlobal()
    LocalGC.collect()
    GlobalGC.collect()
    if (GlobalGC.live() != 1) return -1
    r.value += 2
    return r.value
}
