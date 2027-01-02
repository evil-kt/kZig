package kotlin.math

public actual fun abs(n: Int): Int = if (n < 0) -n else n
public actual fun abs(n: Long): Long = if (n < 0L) -n else n
public actual val Int.sign: Int get() = if (this < 0) -1 else if (this > 0) 1 else 0
public actual val Long.sign: Int get() = if (this < 0L) -1 else if (this > 0L) 1 else 0
public actual val Double.absoluteValue: Double get() = abs(this)
public actual val Float.absoluteValue: Float get() = abs(this)

public actual fun min(a: Double, b: Double): Double = minOf(a, b)
public actual fun max(a: Double, b: Double): Double = maxOf(a, b)
public actual fun min(a: Float, b: Float): Float = minOf(a, b)
public actual fun max(a: Float, b: Float): Float = maxOf(a, b)

public actual fun log(x: Double, base: Double): Double =
    if (base <= 0.0 || base == 1.0) Double.NaN else ln(x) / ln(base)
public actual fun log(x: Float, base: Float): Float = log(x.toDouble(), base.toDouble()).toFloat()

public actual fun Double.pow(x: Double): Double =
    if (x.isNaN() || (x.isInfinite() && abs(this) == 1.0)) Double.NaN else zig.std.math.pow(this, x)
public actual fun Double.pow(n: Int): Double = zig.std.math.pow(this, n.toDouble())
public actual fun Float.pow(x: Float): Float =
    if (x.isNaN() || (x.isInfinite() && abs(this) == 1.0f)) Float.NaN else zig.std.math.pow(this, x)
// An Int exponent above 2^24 can lose parity when converted to Float.
public actual fun Float.pow(n: Int): Float = zig.std.math.pow(toDouble(), n.toDouble()).toFloat()
public actual fun Double.withSign(sign: Double): Double = zig.std.math.copysign(this, sign)
public actual fun Float.withSign(sign: Float): Float = zig.std.math.copysign(this, sign)
public actual fun Double.withSign(sign: Int): Double = withSign(sign.toDouble())
public actual fun Float.withSign(sign: Int): Float = withSign(sign.toFloat())
public actual fun Double.nextUp(): Double = zig.std.math.nextAfter(this, Double.POSITIVE_INFINITY)
public actual fun Double.nextDown(): Double = zig.std.math.nextAfter(this, Double.NEGATIVE_INFINITY)
public actual fun Double.nextTowards(to: Double): Double = if (this == to) to else zig.std.math.nextAfter(this, to)

// Nearest integer, ties to even. Do not lose the sign of a zero result.
public actual fun round(x: Double): Double {
    if (!x.isFinite() || x == 0.0) return x
    val a = abs(x)
    val lo = floor(a)
    val fraction = a - lo
    val up = fraction > 0.5 || (fraction == 0.5 && (lo.toLong() and 1L) != 0L)
    return (if (up) lo + 1.0 else lo).withSign(x)
}

public actual fun round(x: Float): Float = round(x.toDouble()).toFloat()

// Adding 0.5 before taking floor can round the sum to a different integer.
// Convert only after rounding, letting the target's saturating conversion
// handle infinity and out-of-range values.
private fun nearestUp(x: Double): Double {
    if (x.isNaN()) throw IllegalArgumentException("Cannot round NaN value.")
    val lower = floor(x)
    return if (x - lower >= 0.5) lower + 1.0 else lower
}

public actual fun Double.roundToInt(): Int = nearestUp(this).toInt()
public actual fun Double.roundToLong(): Long = nearestUp(this).toLong()
public actual fun Float.roundToInt(): Int = nearestUp(toDouble()).toInt()
public actual fun Float.roundToLong(): Long = nearestUp(toDouble()).toLong()
