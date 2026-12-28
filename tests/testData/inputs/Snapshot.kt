package copies
import kzig.*

class Node(var n: Int, var next: Node? = null)
data class Details(val title: String?, val nums: IntArray)
data class Graph(val head: Node, val alias: Node, val elements: Array<Node>, val details: Details?)

private fun prepare(n: Int): Graph {
    val x = Node(n)
    val y = Node(1, x)
    x.next = y
    return Graph(x, x, arrayOf(y, x, x), Details("node-$n", intArrayOf(40, 2)))
}

private fun operate(g: Graph): Int {
    if (g.head !== g.alias || g.head.next!!.next !== g.head) return -1
    if (g.elements[1] !== g.head || g.elements[0] !== g.head.next || g.elements[2] !== g.elements[1]) return -2
    val details = g.details ?: return -3
    if (details.title != "node-40") return -4
    g.elements[1].n += details.nums[1]
    details.nums[0] = 0
    return g.alias.n
}

@CExport
fun snapshot(n: Int): Int {
    val source = prepare(n)
    val answer = arena(strict = true, input = source) { graph -> operate(graph) }
    if (source.head.n != n || source.details!!.nums[0] != 40) return -10
    return answer
}

@CExport
fun copy_out(n: Int): Int {
    val source = GlobalMemory { prepare(n) }
    val result = arena(input = source) { g ->
        val n1 = operate(g)
        ArenaComplete(Node(n1))
    }.complete { item -> Node(item.n) }
    LocalGC.collect()
    GlobalGC.collect()
    return if (source.head.n == n) result.n else -1
}

@CExport
fun snapshot_nomem(n: Int): Int = arena(capacity = 1, input = prepare(n)) { graph -> graph.head.n }

@CExport
fun snapshot_scalar(n: Int) = arena(input = n) { it + 2 }

@CExport
fun deep(n: Int): Int {
    var head = Node(0)
    for (i in 1..n) head = Node(i, head)
    return arena(input = head, capacity = 524288) { input ->
        var cursor = input
        var count = 1
        while (cursor.next != null) {
            cursor = cursor.next!!
            count++
        }
        count
    }
}

data class Lists(val left: ArrayList<Node>, val right: ArrayList<Node>)

@CExport
fun snapshot_list(): Int {
    val a = ArrayList<Node>(1)
    a.add(Node(40))
    val answer = arena(input = Lists(a, a)) { items ->
        items.left.add(Node(2))
        items.right[0].n += items.right[1].n
        items.left[0].n
    }
    return if (a.size == 1 && a[0].n == 40) answer else -1
}

@CExport
fun snapshot_ring(n: Int): Int {
    val first = Node(0)
    var last = first
    for (i in 1 until n) last = Node(i, last)
    first.next = last
    return arena(input = last, capacity = 8192) { start ->
        var cursor = start
        for (i in 0 until n) cursor = cursor.next!!
        if (cursor === start) 42 else -1
    }
}
