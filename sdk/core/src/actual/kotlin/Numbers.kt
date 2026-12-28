package kotlin

// Only the SDK linker can bind these six declarations to machine operations.
internal external fun kzPop32(x: Int): Int
internal external fun kzPop64(x: Long): Int
internal external fun kzClz32(x: Int): Int
internal external fun kzClz64(x: Long): Int
internal external fun kzCtz32(x: Int): Int
internal external fun kzCtz64(x: Long): Int

public actual fun Int.countOneBits(): Int = kzPop32(this)
public actual fun Long.countOneBits(): Int = kzPop64(this)
public actual fun Int.countLeadingZeroBits(): Int = kzClz32(this)
public actual fun Long.countLeadingZeroBits(): Int = kzClz64(this)
public actual fun Int.countTrailingZeroBits(): Int = kzCtz32(this)
public actual fun Long.countTrailingZeroBits(): Int = kzCtz64(this)

public actual fun Int.takeHighestOneBit(): Int = if (this == 0) 0 else Int.MIN_VALUE ushr countLeadingZeroBits()
public actual fun Long.takeHighestOneBit(): Long = if (this == 0L) 0L else Long.MIN_VALUE ushr countLeadingZeroBits()
public actual fun Int.takeLowestOneBit(): Int = this and -this
public actual fun Long.takeLowestOneBit(): Long = this and -this

// Kotlin masks shift counts, including zero, full-width and negative counts.
public actual fun Int.rotateLeft(bitCount: Int): Int = (this shl bitCount) or (this ushr -bitCount)
public actual fun Int.rotateRight(bitCount: Int): Int = (this ushr bitCount) or (this shl -bitCount)
public actual fun Long.rotateLeft(bitCount: Int): Long = (this shl bitCount) or (this ushr -bitCount)
public actual fun Long.rotateRight(bitCount: Int): Long = (this ushr bitCount) or (this shl -bitCount)
