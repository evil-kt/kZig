package heap
import kzig.*

class Node(var n: Int, var next: Node? = null)
data class Inline(val n: Node)
data class Envelope(val x: Int, val value: Inline)

private fun create(n: Int) = Node(n)
private fun consume(a: Node, b: Node): Int {
    LocalGC.collect()
    return a.n + b.n
}

private fun cycle(n: Int): Node {
    val a = Node(n)
    val b = Node(2, a)
    a.next = b
    return a
}

private fun interior(n: Int): Ref<Int> {
    val owner = Node(n)
    return Ref(owner.n)
}

private fun element(): Ref<Inline> {
    val items = Array(2) { i -> Inline(Node(41 + i)) }
    return Ref(items[1])
}

private fun held(): Envelope = Envelope(1, Inline(Node(41)))
private fun pending(): Node = try { Node(42) } finally { Node(5) }

private fun dropRing() {
    val head = cycle(40)
    LocalGC.collect()
    if (head.next!!.next !== head) throw IllegalStateException()
}

@CExport
fun roots(): Int {
    if (consume(create(20), create(22)) != 42) return -1
    LocalGC.collect()
    if (LocalGC.live() != 0) return -2
    dropRing()
    if (LocalGC.collect() != 2 || LocalGC.live() != 0) return -3
    val link = interior(42)
    LocalGC.collect()
    if (link.value != 42 || LocalGC.live() != 1) return -4
    val outer = held()
    LocalGC.collect()
    if (outer.value.n.n != 41) return -5
    val result = pending()
    LocalGC.collect()
    if (result.n != 42) return -6
    if (LocalGC.collections() < 6) return -7
    val view = element()
    LocalGC.collect()
    if (view.value.n.n != 42) return -8
    return 42
}

@CExport
fun many(n: Int): Int {
    val values = Array(n) { i -> Node(i) }
    val list = ArrayList<Node>()
    for (i in 0 until n) list.add(values[i])
    LocalGC.collect()
    return list[n - 1].n + values[0].n
}
