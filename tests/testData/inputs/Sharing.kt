package sharinglayouts

import kzig.*

@ValueInterface interface Payload { fun score(): Int }
data class Position(val x: Int, val y: Int) : Payload {
    override fun score() = x + y
}
data class Size(val width: Int, val height: Int) : Payload {
    override fun score() = width - height
}
data class Matrix(val left: Long, val right: Long, val extra: Long) : Payload {
    override fun score() = left.toInt()
}
data class Packet<T : Payload>(val sequence: Long, @Inline val payload: T)

@NoAlloc @NoThrow @NoBlock @NoShared
fun <T : Payload> choose(flag: Boolean, first: T, second: T): T = if (flag) first else second

fun <T : Payload> bounce(x: T, n: Int): T = if (n > 0) bounce(x, n - 1) else x
fun <T : Payload> box(value: T): Any = value
fun <T : Payload> relay(value: T): Any = box(value)
fun <T : Payload> score(value: T) = value.score()
fun <T : Payload> indirect(value: T) = score(value)
fun <@Erased T : Payload> erased(value: T): T = value
fun <@Specialized T : Payload> separate(value: T): T = value
fun <T : Payload> sequence(packet: ReadOnlyRef<Packet<T>>) = packet.value.sequence

@CExport fun select_value(n: Int, flag: Boolean): Int {
    val p = bounce(choose(flag, Position(n, 1), Position(2, 3)), 5)
    val s = bounce(choose(flag, Size(4, 5), Size(6, n)), 7)
    val a = relay(p)
    val b = relay(s)
    LocalGC.collect()
    if (a !is Position || b !is Size) return -1
    if (indirect(p) != p.x + p.y || indirect(s) != s.width - s.height) return -2
    if (separate(p) != p || separate(s) != s) return -3
    if (erased(s) != s || erased(Matrix(1, 2, 3)).extra != 3L) return -4
    return p.x + s.height
}

@CExport fun read_sequence(n: Long): Long {
    val small = Packet(n, Position(1, 2))
    val large = Packet(n + 1, Matrix(1, 2, 3))
    return sequence(Ref(small)) + sequence(Ref(large))
}
