@file:Suppress("UNUSED_PARAMETER", "NOTHING_TO_INLINE", "UNUSED", "UNCHECKED_CAST")
package zig.types

// Signatures for K2. These classes never become objects or JVM wrappers.
interface ZigOpaque
interface ZigLength
interface ZigPointerSpec
interface ZigSingleMutable : ZigPointerSpec
interface ZigSingleConst : ZigPointerSpec
interface ZigManyMutable : ZigPointerSpec
interface ZigManyConst : ZigPointerSpec
interface ZigCMutable : ZigPointerSpec
interface ZigCConst : ZigPointerSpec
interface ZigMutable : ZigPointerSpec
interface ZigReadOnly : ZigPointerSpec
interface ZigSentinel<N : ZigLength, P : ZigPointerSpec> : ZigPointerSpec
interface ZigAligned<N : ZigLength, P : ZigPointerSpec> : ZigPointerSpec
interface ZigVolatile<P : ZigPointerSpec> : ZigPointerSpec
interface ZigAllowZero<P : ZigPointerSpec> : ZigPointerSpec
interface ZigAddressSpace<A, P : ZigPointerSpec> : ZigPointerSpec

typealias SingleMutable = ZigSingleMutable
typealias SingleConst = ZigSingleConst
typealias Mutable = ZigMutable
typealias ReadOnly = ZigReadOnly
typealias Ptr<T> = ZigPtr<T, ZigSingleMutable>
typealias ConstPtr<T> = ZigPtr<T, ZigSingleConst>
typealias ManyPtr<T> = ZigPtr<T, ZigManyMutable>
typealias ConstManyPtr<T> = ZigPtr<T, ZigManyConst>
typealias CPtr<T> = ZigPtr<T, ZigCMutable>
typealias ConstCPtr<T> = ZigPtr<T, ZigCConst>
typealias Slice<T> = ZigSlice<T, ZigMutable>
typealias ConstSlice<T> = ZigSlice<T, ZigReadOnly>
typealias SentinelSlice<T, N, P> = ZigSlice<T, ZigSentinel<N, P>>
typealias AlignedPtr<T, N> = ZigPtr<T, ZigAligned<N, ZigSingleMutable>>

class ZigPtr<T, P : ZigPointerSpec> private constructor() {
    val isNull: Boolean get() = error("Zig pointer")
    var value: T get() = error("Zig pointer")
        set(value) = error("Zig pointer")
    operator fun get(index: Int): T = error("Zig pointer")
    operator fun set(index: Int, value: T): Unit = error("Zig pointer")
}
class ZigSlice<T, P : ZigPointerSpec> private constructor() {
    val size: Int get() = error("Zig slice")
    val len: ULong get() = error("Zig slice")
    operator fun get(index: Int): T = error("Zig slice")
    operator fun set(index: Int, value: T): Unit = error("Zig slice")
}
class ZigArray<T, N : ZigLength> private constructor() {
    val size: Int get() = error("Zig array")
    val len: ULong get() = error("Zig array")
    operator fun get(index: Int): T = error("Zig array")
    operator fun set(index: Int, value: T): Unit = error("Zig array")
}
fun <T, N : ZigLength> zigArrayOf(vararg values: T): ZigArray<T, N> = error("Zig array")
fun <T> zigPtr(value: kzig.Ref<T>): Ptr<T> = error("Zig borrow")
fun <T> zigPtr(value: kzig.ReadOnlyRef<T>): ConstPtr<T> = error("Zig borrow")
fun <T> zigSlice(value: Array<T>): Slice<T> = error("Zig borrow")
fun zigSlice(value: ByteArray): Slice<UByte> = error("Zig borrow")
fun zigSlice(value: CharArray): Slice<UShort> = error("Zig borrow")
fun zigSlice(value: IntArray): Slice<Int> = error("Zig borrow")
fun zigSlice(value: ShortArray): Slice<Short> = error("Zig borrow")
fun zigSlice(value: LongArray): Slice<Long> = error("Zig borrow")
fun zigSlice(value: FloatArray): Slice<Float> = error("Zig borrow")
fun zigSlice(value: DoubleArray): Slice<Double> = error("Zig borrow")
fun zigSlice(value: BooleanArray): Slice<Boolean> = error("Zig borrow")
val <T> Slice<T>.ptr: ManyPtr<T> get() = error("Zig slice")
val <T> ConstSlice<T>.ptr: ConstManyPtr<T> get() = error("Zig slice")
val <T, N : ZigLength> SentinelSlice<T, N, ZigMutable>.ptr: ZigPtr<T, ZigSentinel<N, ZigManyMutable>> get() = error("Zig slice")
val <T, N : ZigLength> SentinelSlice<T, N, ZigReadOnly>.ptr: ZigPtr<T, ZigSentinel<N, ZigManyConst>> get() = error("Zig slice")
fun <T> Ptr<T>.asConst(): ConstPtr<T> = error("Zig pointer")
fun <T> Slice<T>.asConst(): ConstSlice<T> = error("Zig slice")

interface ZigError
interface ZigUnion<U>
class ZigResult<T, E : ZigError> private constructor() {
    val isOk: Boolean get() = error("Zig result")
    val isSuccess: Boolean get() = error("Zig result")
    val isFailure: Boolean get() = error("Zig result")
    fun isError(error: E): Boolean = kotlin.error("Zig result")
    fun errorOrNull(): E? = error("Zig result")
    fun getOrDefault(default: T): T = error("Zig result")
    fun getOrElse(recover: (E) -> T): T = error("Zig result")
    fun getOrThrow(): T = error("Zig result")
}
fun ZigError.errorName(): ConstSlice<UByte> = error("Zig error")
fun <T, E : ZigError> zigOk(value: T): ZigResult<T, E> = error("Zig result")
fun <T, E : ZigError> zigErr(error: E): ZigResult<T, E> = kotlin.error("Zig result")
fun <F : Function<*>> zigClosure(fn: F): ZigClosure<F> = error("Zig closure")
class ZigClosure<F : Function<*>> private constructor() {
    fun retain(): ZigClosure<F> = error("Zig closure")
    fun release(): Unit = error("Zig closure")
}
class ZigFunction<F : Function<*>> private constructor()
class ZigCFunction<F : Function<*>> private constructor()
class ZigType<T> private constructor() {
    val size: Int get() = error("Zig type")
    val alignment: Int get() = error("Zig type")
}
fun <T> zigType(): ZigType<T> = error("Zig type")
fun <T> zigSizeOf(): Int = error("Zig type")
fun <T> zigAlignOf(): Int = error("Zig type")

typealias ZigU128 = ZigUInt<N128>
typealias ZigI128 = ZigInt<N128>
typealias ZigF16 = ZigFloat<N16>
typealias ZigF128 = ZigFloat<N128>
class ZigInt<N : ZigLength> private constructor() {
    operator fun plus(other: ZigInt<N>): ZigInt<N> = error("Zig number")
    operator fun minus(other: ZigInt<N>): ZigInt<N> = error("Zig number")
    operator fun times(other: ZigInt<N>): ZigInt<N> = error("Zig number")
    fun toInt(): Int = error("Zig number")
    fun toLong(): Long = error("Zig number")
    fun toULong(): ULong = error("Zig number")
    fun toDouble(): Double = error("Zig number")
}
fun <N : ZigLength> zigInt(value: Long): ZigInt<N> = error("Zig number")
class ZigUInt<N : ZigLength> private constructor() {
    operator fun plus(other: ZigUInt<N>): ZigUInt<N> = error("Zig number")
    operator fun minus(other: ZigUInt<N>): ZigUInt<N> = error("Zig number")
    operator fun times(other: ZigUInt<N>): ZigUInt<N> = error("Zig number")
    fun toInt(): Int = error("Zig number")
    fun toLong(): Long = error("Zig number")
    fun toULong(): ULong = error("Zig number")
    fun toDouble(): Double = error("Zig number")
}
fun <N : ZigLength> zigUInt(value: ULong): ZigUInt<N> = error("Zig number")
class ZigFloat<N : ZigLength> private constructor() {
    operator fun plus(other: ZigFloat<N>): ZigFloat<N> = error("Zig number")
    operator fun minus(other: ZigFloat<N>): ZigFloat<N> = error("Zig number")
    operator fun times(other: ZigFloat<N>): ZigFloat<N> = error("Zig number")
    fun toInt(): Int = error("Zig number")
    fun toLong(): Long = error("Zig number")
    fun toULong(): ULong = error("Zig number")
    fun toDouble(): Double = error("Zig number")
}
fun <N : ZigLength> zigFloat(value: Double): ZigFloat<N> = error("Zig number")
