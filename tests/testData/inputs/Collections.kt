package collection

import kzig.*

@CStruct data class Item(val kind: Byte, var id: Int, val flags: Byte)
private fun read(list: List<Item>, index: Int) = list[index]

@CExport
fun arrays(n: Int): Int {
    val a = Array(n) { i -> Item(1, i, 2) }
    val b = arrayOf(Item(4, 4, 4), Item(1, 3, 4))
    val ids = IntArray(3)
    val c = ArrayList<Item>(1)
    c.add(b[0])
    val view: List<Item> = c.asReversed()
    for (i in 0 until a.size) c.add(a[i])
    if (elementStride(a) != 12 || elementStride(c) != 12) return -1
    if (view.size != n + 1 || read(view, 0).id != n - 1) return -2
    a[0] = b[1]
    c[0] = b[0]
    ids[0] = c.size
    val d = listOf(b[0], a[0])
    val clone = a.copyOf()
    var first = clone[0]
    first.id++
    if (first.id != 4 || a[0].id != 3 || clone[0].id != 3) return -3
    if (ids[1] != 0) return -4
    return read(c, 0).id + read(d, 1).id + ids[0]
}
