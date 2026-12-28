package scalars
import kzig.CExport
@CExport fun longAdd(a:Long,b:Long):Long = a+b
@CExport fun longDiv(a:Long,b:Int):Long = a/b
@CExport fun small(a:Short,b:Byte):Int = a+b
@CExport fun product(a:Float,b:Float):Float = a*b
@CExport fun mixed(a:Double,b:Int):Double = a+b
@CExport fun uShift(a:Long,b:Int):Long = a ushr b
@CExport fun less(a:Long,b:Int):Boolean = a<b
@CExport fun charCode(c:Char):Int = c.code
@CExport fun boundary():Long = Long.MIN_VALUE
@CExport fun max():Int = Int.MAX_VALUE
@CExport fun odd(a:Int):Boolean = (a and 1)!=0
@CExport fun cast(n:Int):Byte = n.toByte()
@CExport fun convert(n:Double):Int = n.toInt()
@CExport fun widen(n:Float):Double = n.toDouble()

@CExport fun longRem(a:Long, b: Long) = a % b
@CExport fun doubleDiv(a:Double, b:Double) = a/b
@CExport fun unary(a:Float):Float = -a
@CExport fun toLong(n:Double):Long = n.toLong()
@CExport fun toChar(n:Int):Char = n.toChar()
@CExport fun negate(n:Long):Long = -n
@CExport fun floatLt(a:Double,b:Double) = a < b
@CExport fun floatingEq(a:Float,b:Float) = a == b
@CExport fun intToFloat(a:Int) = a.toFloat()
@CExport fun both(a:Boolean, b:Boolean) = a and b
@CExport fun primitiveName(i32: Int, u16: Int) = i32 + u16
