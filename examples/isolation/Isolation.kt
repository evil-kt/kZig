@file:OptIn(
    kzig.ExperimentalWorkers::class,
    kzig.ExperimentalWeakRoots::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package example.isolation

import kzig.*
import kotlin.concurrent.atomics.*

class Node(var n: Int, var next: Node? = null)
data class PairOfNodes(val head: Node, val other: Node)
data class Reply(val delta: Int, var observed: Int)
class Totals(val result: AtomicInt)

private fun circle(size: Int): Node {
    val first = Node(40)
    var last = first
    for (i in 1 until size) last = Node(i, last)
    first.next = last
    return first
}

private fun calculate(head: Node, size: Int, index: Int): Int {
    // Each worker owns its channel. No mutable aliases cross the thread boundary.
    val channel = SelfHostMemory.alloc(Reply(index, 0))
    try {
        val answer = arena(input = PairOfNodes(head, head), capacity = 131072) { graph ->
            val number = Ref(graph.head.n)
            number.value += channel.delta
            var cursor = graph.head
            for (i in 0 until size) cursor = cursor.next!!
            channel.observed = if (cursor === graph.other) cursor.n else -1
            ArenaComplete(graph.other)
        }.complete { item -> Node(item.n) }
        LocalGC.collect()
        if (answer.n != channel.observed || head.n != 40) return -2
        return answer.n
    } finally {
        SelfHostMemory.free(channel)
    }
}

// Pass only scalar values and opaque tokens. Each open registers the worker's
// own shared root before it can inspect the object.
private fun dispatch(readKey: Long, writeKey: Long, weak: Long, size: Int, threads: Int): IntArray =
    parallelInt(threads) { index ->
        val reader = GlobalMemory.open<Node>(readKey).value
        val writer = GlobalMemory.open<Totals>(writeKey).value
        if (index % 2 == 0) GlobalGC.collect()
        val answer = calculate(reader, size, index)
        LocalGC.collect()
        if (index % 2 == 1) GlobalGC.collect()
        if (GlobalMemory.openWeak<Node>(weak) === reader) writer.result += answer
        answer
    }

private fun batch(size: Int, threads: Int): Int {
    val graph = GlobalMemory { circle(size) }
    val total = GlobalMemory { Totals(AtomicInt(0)) }
    val root = GlobalMemory.root(graph)
    try {
        val sink = GlobalMemory.root(total)
        try {
            val weak = GlobalMemory.weak(graph)
            try {
                val values = dispatch(GlobalMemory.token(root), GlobalMemory.token(sink), weak, size, threads)
                for (i in 0 until threads) if (values[i] != 40 + i) return -3
                val sum = values.sum()
                return if (sum == total.result.load()) sum else -4
            } finally {
                GlobalMemory.releaseWeak(weak)
            }
        } finally {
            GlobalMemory.release(sink)
        }
    } finally {
        GlobalMemory.release(root)
    }
}

fun main(args: Array<String>): Int {
    val size = if (args.size > 0) args[0].toInt() else 17
    val threads = if (args.size > 1) args[1].toInt() else 4
    val rounds = if (args.size > 2) args[2].toInt() else 5
    if (size < 1 || size > 1024 || threads < 0 || threads > 64 || rounds < 1) {
        println("usage: isolation [nodes:1..1024] [threads:0..64] [rounds:1..]")
        return 3
    }
    val expected = 40 * threads + threads * (threads - 1) / 2
    for (i in 0 until rounds) {
        val result = batch(size, threads)
        if (result != expected) {
            println("bad sum = $result at $i")
            return 1
        }
        // The last holder in the caller has left scope. A new round should
        // reclaim the graph, the counter and the wrapper together.
        LocalGC.collect()
        GlobalGC.collect()
        val live = GlobalGC.live()
        if (live != 0) {
            println("leaked $live after $i")
            return 2
        }
    }
    println("size=$size threads=$threads rounds=$rounds total=$expected")
    return 0
}
