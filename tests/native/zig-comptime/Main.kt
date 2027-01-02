import zig.types.*
import zig.native.shapes.*

fun main() {
    val a: Block = zigArrayOf(10, 5, 7, 20)
    val p: Quad = create(a)
    println(total(p))
    println(total(Quad(a, zigUInt<N96>(12uL))))
    println(p.data[2])
    println(vectorSum(asVector(a)))
    val value: Code = zigUInt<N24>(41uL)
    println(addOne(value).toInt())
    val pair = implicit()
    println(pair.data[0].toInt() + pair.data[1].toInt())
    println(zigSizeOf<DoubleWord>())
    println(genericSize(a).toInt())
    val full: Packet<Int, N3> = fill<Int, N3>(42)
    println(last(full))
    val longer: ZigArray<Int, N5> = grow<Int, N2>(42)
    val shorter: ZigArray<Int, N3> = grow<Int, N1>(41)
    println(longer[4])
    println(shorter.size)
    val wide: ULong = widen<UInt>(42u)
    println(wide.toInt())
    println(zigSizeOf<Packet<Int, N2>>() == zigSizeOf<Quad>())
}
