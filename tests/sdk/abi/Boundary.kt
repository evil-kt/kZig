import kzig.CExport
import kzig.CStruct

@CStruct data class Pixel(val a: UByte, val c: UShort, val rgb: UInt, val serial: ULong)

@CExport fun buildPixel(a: UByte, c: UShort, rgb: UInt, serial: ULong): Pixel = Pixel(a, c, rgb, serial)
@CExport fun asBits(x: ULong): UInt = (x xor (x shr 32)).toUInt()
@CExport fun widen(x:UInt):ULong = x.toULong()
@CExport fun unsignedCompare(x:UInt, y:UInt) = x.compareTo(y)
@CExport fun high(a:UByte,b:UShort):UInt = (a.toUInt() shl 16) or b.toUInt()
