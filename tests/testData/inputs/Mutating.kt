package mutate

import kzig.CExport
import kzig.LocalGC

interface Change {
    fun add(delta: Int)
    fun current(): Int
}
data class Count(var value: Int) : Change {
    override fun add(delta: Int) { value += delta }
    override fun current() = value
}
class Counter(var value: Int) : Change {
    override fun add(delta: Int) { value += delta }
    override fun current() = value
}

private fun adjust(v: Change) { v.add(2) }

@CExport
fun mutation(): Int {
    var value = Count(40)
    val view: Change = value
    val sameBox = view
    value.add(1)
    adjust(sameBox)
    LocalGC.collect()
    if (value.value != 41 || view.current() != 42) return -1
    val state = Counter(40)
    val byIdentity: Change = state
    adjust(byIdentity)
    if (state.value != 42 || byIdentity.current() != 42) return -2
    return (view as Count).value
}
