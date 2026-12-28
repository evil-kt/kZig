package sharing
import kzig.*

interface NumberView { fun read(): Int }

class Node(var n: Int, var child: Node? = null) : NumberView {
    override fun read(): Int = n
}

class Other(var n: Int)

private fun virtual(view: NumberView): Int = view.read()
private fun scalar(x: Node): Int = x.n

@CExport
fun publish(n: Int): Long {
    val root = GlobalMemory { Node(n, Node(2)) }
    return GlobalMemory.token(GlobalMemory.root(root))
}

@CExport
fun inspect(token: Long): Int {
    val root = GlobalMemory.open<Node>(token)
    val a = root.value
    val b = a.child!!
    val fromIsolated = arena(strict = true) { 0 }
    return virtual(a) + scalar(b) + fromIsolated
}

@CExport
fun wrong_type(token: Long): Int {
    return GlobalMemory.open<Other>(token).n
}

@CExport
fun retire(token: Long): Int {
    val a = GlobalMemory.open<Node>(token)
    val b = a
    val keep = a.value
    if (!GlobalMemory.release(b) || GlobalMemory.release(a)) return -1
    GlobalGC.collect()
    return keep.n + keep.child!!.n
}

@CExport fun shared_collect(): Int = GlobalGC.collect()
@CExport fun shared_live(): Int = GlobalGC.live()

private fun dropAfterRead(key: Long): Int {
    val handle = GlobalMemory.open<Node>(key)
    val borrowed = handle.value.child!!
    if (!GlobalMemory.release(handle)) return -1
    LocalGC.collect()
    GlobalGC.collect()
    return borrowed.n
}

@CExport
fun rebuild(key: Long): Int {
    val last = dropAfterRead(key)
    LocalGC.collect()
    GlobalGC.collect()
    return if (last == 2 && GlobalGC.live() == 0) 42 else -1
}

@Isolated external fun inside_isolation(): Int

@CExport
fun strict_window(key: Long): Int {
    val node = GlobalMemory.open<Node>(key).value
    val result = arena(strict = true) { inside_isolation() }
    return result + node.n
}

private fun fromBorrow(ref: ReadOnlyRef<Int>) = ref.value
@CExport
fun by_ref(token: Long): Int {
    val first = GlobalMemory.open<Node>(token).value
    val r = Ref(first.n)
    return fromBorrow(r) + first.child!!.n
}

external fun native_callback(key: Long, retire: Boolean): Int

@CExport
fun reenter(key: Long, retire: Boolean): Int {
    val before = GlobalMemory.open<Node>(key).value
    val local = Node(2)
    val answer = native_callback(key, retire)
    LocalGC.collect()
    GlobalGC.collect()
    return if (answer == 42 && before.child!!.n == local.n) before.n + local.n else -1
}

@CExport
fun callback_retire(key: Long): Int {
    val ref = GlobalMemory.open<Node>(key)
    if (!GlobalMemory.release(ref)) return -1
    LocalGC.collect()
    GlobalGC.collect()
    return 42
}
