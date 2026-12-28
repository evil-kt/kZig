package kotlin

internal external fun kzBits32(x: Float): Int
internal external fun kzBits64(x: Double): Long
internal external fun kzFromBits32(x: Int): Float
internal external fun kzFromBits64(x: Long): Double

public actual fun Float.toRawBits(): Int = kzBits32(this)
public actual fun Double.toRawBits(): Long = kzBits64(this)
public actual fun Float.Companion.fromBits(bits: Int): Float = kzFromBits32(bits)
public actual fun Double.Companion.fromBits(bits: Long): Double = kzFromBits64(bits)
public actual fun Float.toBits(): Int = if (isNaN()) 0x7fc00000 else toRawBits()
public actual fun Double.toBits(): Long = if (isNaN()) 0x7ff80000_00000000L else toRawBits()

public actual fun Float.isNaN(): Boolean = this != this
public actual fun Double.isNaN(): Boolean = this != this
public actual fun Float.isFinite(): Boolean = (toRawBits() and 0x7fffffff) < 0x7f800000
public actual fun Double.isFinite(): Boolean = (toRawBits() and 0x7fffffff_ffffffffL) < 0x7ff00000_00000000L
public actual fun Float.isInfinite(): Boolean = (toRawBits() and 0x7fffffff) == 0x7f800000
public actual fun Double.isInfinite(): Boolean = (toRawBits() and 0x7fffffff_ffffffffL) == 0x7ff00000_00000000L
