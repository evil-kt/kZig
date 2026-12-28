package bench
import kzig.*

class Item(val id: Int, val next: Item?)
data class Roots(val a: Item, val b: Item)
data class Inputs(val a: Int, val b: Int)
external fun ticks(): Long
@Isolated external fun consume(a: Int, b: Int): Int

@CExport
fun measure_snapshot(nodes: Int, rounds: Int, mode: Int): Long {
    var head = Item(1, null)
    for (i in 1 until nodes) head = Item(i + 1, head)
    val graph = Roots(head, head)
    val channel = SelfHostMemory.alloc(Inputs(0, 0))
    var total = 0
    val start = ticks()
    for (i in 0 until rounds) {
        val result = when (mode) {
            0 -> arena(input = graph, capacity = 262144) { copy -> consume(copy.a.id, copy.b.id) }
            1 -> arena(input = Inputs(graph.a.id, graph.b.id)) { copy -> consume(copy.a, copy.b) }
            else -> {
                channel.value = Inputs(graph.a.id, graph.b.id)
                arena(strict = true) { consume(channel.a, channel.b) }
            }
        }
        total += result
    }
    val elapsed = ticks() - start
    SelfHostMemory.free(channel)
    return if (total == nodes * rounds * 2) elapsed else -1L
}
