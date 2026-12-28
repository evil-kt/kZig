package memory

import kzig.*

class Packet(val code: Int, val bytes: ByteArray)
class Node(var x: Int)
class Parent(var child: Node)

private fun node(n: Int) = Node(n)
private fun link(parent: Parent, child: Node) { parent.child = child }
private fun fill(r: SelfHostMemoryRef<Int>, x: Int) { r.value = x }

@CExport
fun isolated(address: Long): Int {
    val channel = SelfHostMemory.attach<Int>(address)
    return arena(strict = true, capacity = 1024) {
        val temp = node(channel.value + 1)
        fill(channel, temp.x)
        temp.x
    }
}

@CExport
fun scopes(n: Int): Int {
    val channel = SelfHostMemory.alloc(n)
    val x = arena(strict = true, capacity = 1024) {
        val parent = Parent(node(1))
        link(parent, node(channel.value))
        channel.value = parent.child.x + 1
        parent.child.x
    }
    val out = arena {
        val temp = Packet(x, byteArrayOf(1, 2))
        ArenaComplete(temp)
    }.complete { tmp -> Packet(tmp.code + 1, tmp.bytes.copyOf()) }
    val copy = arena {
        val temp = Node(3)
        LocalMemory { Node(temp.x + channel.value) }
    }
    SelfHostMemory.free(channel)
    return copy.x + out.code + out.bytes[0].toInt()
}

@CExport
fun nested(n: Int): Int = arena {
    val x = node(n)
    arena {
        val y = node(x.x + 2)
        y.x
    }
}

@CExport
fun empty(): Int = arena { 42 }

@CExport
fun early(n: Int): Int {
    val result = arena {
        val p = Node(n)
        if (p.x == 1) return 42
        30
    }
    return result
}

@CExport
fun strict_complete(n: Int): Int {
    val output = arena(strict = true, capacity = 256) {
        ArenaComplete(Node(n + 1))
    }.complete { borrowed -> Node(borrowed.x + 1) }
    return output.x
}

@CExport
fun caller_buffer(address: Long): Int {
    val buffer = SelfHostMemory.attach<Byte>(address)
    return arena(strict = true, capacity = 96, buffer = buffer) {
        val p = node(40)
        val values = IntArray(1)
        values[0] = 2
        p.x + values[0]
    }
}

@CExport fun touch_gc(): Int = GlobalGC.live() + LocalGC.collections()
