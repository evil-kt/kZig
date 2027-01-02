package kotlin

public actual fun Int.countOneBits(): Int = zig.builtin.popCount(this)
public actual fun Long.countOneBits(): Int = zig.builtin.popCount(this)
public actual fun Int.countLeadingZeroBits(): Int = zig.builtin.clz(this)
public actual fun Long.countLeadingZeroBits(): Int = zig.builtin.clz(this)
public actual fun Int.countTrailingZeroBits(): Int = zig.builtin.ctz(this)
public actual fun Long.countTrailingZeroBits(): Int = zig.builtin.ctz(this)

public actual fun Int.takeHighestOneBit(): Int = if (this == 0) 0 else Int.MIN_VALUE ushr countLeadingZeroBits()
public actual fun Long.takeHighestOneBit(): Long = if (this == 0L) 0L else Long.MIN_VALUE ushr countLeadingZeroBits()
public actual fun Int.takeLowestOneBit(): Int = this and -this
public actual fun Long.takeLowestOneBit(): Long = this and -this

// Kotlin masks shift counts, including zero, full-width and negative counts.
public actual fun Int.rotateLeft(bitCount: Int): Int = (this shl bitCount) or (this ushr -bitCount)
public actual fun Int.rotateRight(bitCount: Int): Int = (this ushr bitCount) or (this shl -bitCount)
public actual fun Long.rotateLeft(bitCount: Int): Long = (this shl bitCount) or (this ushr -bitCount)
public actual fun Long.rotateRight(bitCount: Int): Long = (this ushr bitCount) or (this shl -bitCount)
