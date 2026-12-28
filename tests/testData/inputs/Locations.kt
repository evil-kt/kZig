package locations
import kzig.*

data class Point(var x: Int, var flag: Byte) {
    fun add(delta: Int) { x += delta }
}
data class Outer(var point: Point)
class Node(val n: Int)
data class Leaf(var child: Node)
data class Root(var leaf: Leaf)

external fun step(n: Int): Int
private fun borrow(items: Array<Outer>, i: Int) = Ref(items[i].point.x)
private fun keep(n: Int): Ref<Node> {
    val a = Array(3) { Root(Leaf(Node(n + it))) }
    return Ref(a[1].leaf.child)
}
private fun amount(): Int {
    LocalGC.collect()
    return step(20)
}

@CExport
fun nested_slots(): Int {
    val a = Array(2) { Outer(Point(it, 0)) }
    val old = a[1]
    a[step(1)].point.x = step(11)
    a[step(1)].point.x++
    a[step(1)].point.add(amount())
    val alias = borrow(a, step(1))
    LocalGC.collect()
    alias.value += 10
    Ref(a[1].point.flag).value = 7
    if (old.point.x != 1 || a[1].point.flag.toInt() != 7 || a[0].point.x != 0) return -1
    return a[1].point.x
}

@CExport
fun retained_slot(): Int {
    val alias = keep(40)
    LocalGC.collect()
    val x = alias.value.n
    alias.value = Node(x + 1)
    LocalGC.collect()
    return alias.value.n
}

@CExport
fun invalid_slot(i: Int) {
    val items = Array(1) { Outer(Point(it, 0)) }
    items[i].point.x = step(0)
}
