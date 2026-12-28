package refs

import kzig.*

data class Point(var x: Int, var value: Int) {
    fun move(delta: Int) { x += delta }
    fun readX(): Int = x
}
class State(var y: Int)

external fun tick(x: Int): Int

private fun getRef(r: Ref<Point>): Ref<Point> {
    tick(1)
    return r
}

private fun read(r: ReadOnlyRef<Point>) = r.x
private fun add(r: Ref<Int>, n: Int) { r.value += n }

private fun borrowed(n: Int): Ref<Point> {
    var local = Point(n, 0)
    return Ref(local)
}

@CExport
fun references(): Int {
    var p = Point(1, 3)
    val copy = p
    val r = Ref(p)
    val alias = r
    p = Point(10, 7)
    getRef(alias).x++
    if (p.x != 11 || read(r) != 11 || copy.x != 1) return -1
    if (r.value.value != 7) return -2
    add(Ref(p.x), 2)
    if (alias.access { it.x } != 13) return -3
    alias.value = Point(19, 8)
    if (p.x != 19 || r.readOnly().x != 19) return -4
    val bytes = ByteArray(3)
    val b = Ref(bytes[1])
    b.value = 23
    if (bytes[0].toInt() != 0 || bytes[2].toInt() != 0) return -5
    val escaped = borrowed(40)
    escaped.move(2)
    if (escaped.readX() != 42 || borrowed(2).x != 2 || escaped.x != 42) return -6
    return p.x + bytes[1].toInt()
}
