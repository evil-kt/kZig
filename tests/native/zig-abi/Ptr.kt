import kzig.CExport
import zig.types.*

@CExport
fun pass(p: Ptr<Int>): Ptr<Int> {
    p.value += 1
    return p
}

@CExport fun readPtr(p: ConstPtr<Int>): Int = p.value
@CExport fun optionalPtr(p: Ptr<Int>?): Ptr<Int>? = p
@CExport fun readNested(p: Ptr<Ptr<Int>>) = p.value.value
@CExport fun raw(p: CPtr<Int>): CPtr<Int> = p
@CExport fun width() = zigSizeOf<Ptr<Int>>()
@CExport fun arrayBytes() = zigSizeOf<ZigArray<Int, N3>>()

@kzig.CStruct data class Block(val samples: ZigArray<Int,N3>, val scale: Int)
@CExport fun blockTotal(p: ConstPtr<Block>): Int {
    val x = p.value
    return (x.samples[0] + x.samples[1] + x.samples[2]) * x.scale
}
@CExport fun rawIsNull(p: CPtr<Int>): Boolean = p.isNull
