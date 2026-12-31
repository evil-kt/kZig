package targets
import kzig.*

class Message(val n: Int, val data: IntArray)

private fun decode(n: Int, target: MemoryScope = LocalMemory): Message = arena {
    val tmp = Message(n, intArrayOf(n, 2))
    target { Message(tmp.n, tmp.data.copyOf()) }
}

private fun MemoryScope.relay(n: Int): Message = decode(n, this)
private inline fun <@kzig.AllowAnyBound T> create(target: MemoryScope, produce: () -> T): T = target { produce() }

@CExport
fun scope_targets(n: Int): Int {
    val alias: MemoryScope = GlobalMemory
    val local = decode(n)
    val shared = alias.relay(n)
    val h = GlobalMemory.root(shared)
    val channel = create(SelfHostMemory) { SelfHostMemory.alloc(n + 1) }
    val result = arena(strict = true) { channel.value + 1 }
    SelfHostMemory.free(channel)
    LocalGC.collect()
    GlobalGC.collect()
    val ok = local.n == n && h.value.data[0] == n && h.value.data[1] == 2
    if (!GlobalMemory.release(h)) return -1
    return if (ok) result else -2
}

@CExport fun collect_targets() = GlobalGC.collect()
