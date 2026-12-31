package kzig

/** Expose this function using a plain C symbol. */
@Target(AnnotationTarget.FUNCTION)
annotation class CExport

@Target(AnnotationTarget.CLASS)
annotation class IdentityClass

@Target(AnnotationTarget.CLASS)
annotation class CStruct

/** This record must stay adaptive in the final program. */
@Target(AnnotationTarget.CLASS)
annotation class MustAuto

/** Expand logical fields in the enclosing record. The projection has no address. */
@Target(AnnotationTarget.PROPERTY)
annotation class Inline(val depth: Int = Int.MAX_VALUE)

/** All implementations, including those via subinterfaces, must be values. */
@Target(AnnotationTarget.CLASS)
annotation class ValueInterface

/** Permit the universal upper bound for this parameter only. */
@Target(AnnotationTarget.TYPE_PARAMETER)
annotation class AllowAnyBound

/** The supplied argument must be a supertype of this class. */
@Target(AnnotationTarget.TYPE_PARAMETER)
annotation class LowerBound(val value: kotlin.reflect.KClass<*>)

@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE_PARAMETER)
annotation class MinSize(val bytes: Int)

@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE_PARAMETER)
annotation class MaxSize(val bytes: Int)

@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE_PARAMETER)
annotation class MaxAlign(val bytes: Int)

@Target(AnnotationTarget.TYPE_PARAMETER)
annotation class ValueOnly

@Target(AnnotationTarget.TYPE_PARAMETER)
annotation class IdentityOnly

@Target(AnnotationTarget.TYPE_PARAMETER)
annotation class CStructOnly

@Target(AnnotationTarget.TYPE_PARAMETER)
annotation class Erased

@Target(AnnotationTarget.TYPE_PARAMETER)
annotation class Specialized

@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
annotation class SpecializationLimit(val count: Int, val strict: Boolean = false)

/** Checked on the implementation and its callees, including implicit allocation. */
@Target(AnnotationTarget.FUNCTION)
annotation class NoAlloc

/** Allocations using the caller's allocator must be resolved at each call site. */
@Target(AnnotationTarget.FUNCTION)
annotation class NoGcAlloc

/** All kZig exceptions, including implicit failures, must be handled within this function. */
@Target(AnnotationTarget.FUNCTION)
annotation class NoThrow

/** Excludes blocking I/O, monitor acquisition, worker joins and explicit GC waits. */
@Target(AnnotationTarget.FUNCTION)
annotation class NoBlock

/** The function must not access the shared heap, including through its arguments. */
@Target(AnnotationTarget.FUNCTION)
annotation class NoShared

/** Distance between two adjacent elements of a continuous buffer, in bytes. */
fun <T> elementStride(array: Array<T>): Int = error("kZig intrinsic")
fun <T> elementStride(list: ArrayList<T>): Int = error("kZig intrinsic")

interface ReadOnlyRef<out T> { val value: T }
interface Ref<T> : ReadOnlyRef<T> { override var value: T }
interface ArenaRef<T> : Ref<T>
interface MemoryRef<T> : Ref<T>
interface GlobalMemoryRef<T> : MemoryRef<T>
interface SelfHostMemoryRef<T> : MemoryRef<T>

@Suppress("FunctionName")
fun <T> Ref(value: T): Ref<T> = error("kZig intrinsic")
fun <T> Ref<T>.readOnly(): ReadOnlyRef<T> = error("kZig intrinsic")
inline fun <T, R> ReadOnlyRef<T>.access(action: (T) -> R): R = action(value)

/** Contracts for native routines. Incorrect annotations are the caller's responsibility. */
@Target(AnnotationTarget.FUNCTION)
annotation class NoEscape
/** Pass a fixed array as a borrowed pointer followed by its element count. */
@Target(AnnotationTarget.VALUE_PARAMETER)
annotation class CBuffer
@Target(AnnotationTarget.VALUE_PARAMETER)
annotation class CReadOnly
@Target(AnnotationTarget.FUNCTION)
annotation class Isolated

sealed interface MemoryScope
object LocalMemory : MemoryScope
@RequiresOptIn("Experimental kZig weak-root API")
@Retention(AnnotationRetention.BINARY)
annotation class ExperimentalWeakRoots

object GlobalMemory : MemoryScope {
    @ExperimentalWeakRoots fun <T : Any> weak(value: T): Long = error("kZig intrinsic")
    @ExperimentalWeakRoots fun <T : Any> openWeak(token: Long): T? = error("kZig intrinsic")
    @ExperimentalWeakRoots fun releaseWeak(token: Long): Boolean = error("kZig intrinsic")
    fun <T : Any> root(value: T): GlobalMemoryRef<T> = error("kZig intrinsic")
    fun <T : Any> open(token: Long): GlobalMemoryRef<T> = error("kZig intrinsic")
    fun <T : Any> token(root: GlobalMemoryRef<T>): Long = error("kZig intrinsic")
    fun <T : Any> release(root: GlobalMemoryRef<T>): Boolean = error("kZig intrinsic")
}
object SelfHostMemory : MemoryScope {
    fun <T> alloc(initial: T): SelfHostMemoryRef<T> = error("kZig intrinsic")
    fun <T> attach(address: Long): SelfHostMemoryRef<T> = error("kZig intrinsic")
    fun <T> free(ref: SelfHostMemoryRef<T>) = Unit
}

inline operator fun <T> MemoryScope.invoke(block: () -> T): T = block()

/** capacity is the fixed byte budget for the isolated part of a strict arena. */
inline fun <T> arena(
    strict: Boolean = false,
    capacity: Int = 65536,
    buffer: SelfHostMemoryRef<Byte>? = null,
    block: () -> T,
): T = block()
/** Copy one closed data graph before entering the region. A value record
 * groups several inputs and preserves aliases shared between its fields. */
inline fun <I, T> arena(
    strict: Boolean = true,
    capacity: Int = 65536,
    buffer: SelfHostMemoryRef<Byte>? = null,
    input: I,
    block: (I) -> T,
): T = block(input)

class ArenaComplete<out T>(val result: T)
inline fun <T, R> ArenaComplete<T>.complete(block: (T) -> R): R = block(result)

/** Explicit UTF-8 boundary. Length and capacity count bytes. No terminator is added. */
fun readUtf8(address: Long, length: Int): String = error("kZig intrinsic")
fun writeUtf8(text: String, address: Long, capacity: Int): Int = error("kZig intrinsic")

object LocalGC {
    fun collect(): Int = error("kZig intrinsic")
    fun live(): Int = error("kZig intrinsic")
    fun collections(): Int = error("kZig intrinsic")
}

object GlobalGC {
    fun collect(): Int = error("kZig intrinsic")
    fun live(): Int = error("kZig intrinsic")
}

/** Monotonic timestamp for a hosted process. Only differences have meaning. */
fun monotonicNanos(): Long = error("kZig intrinsic")

@RequiresOptIn("Experimental structured worker API")
@Retention(AnnotationRetention.BINARY)
annotation class ExperimentalWorkers

/** Start count indexed workers and join every started worker before returning.
 * An experimental invocation accepts 0 through 64 workers. */
@ExperimentalWorkers
fun parallelInt(count: Int, action: (Int) -> Int): IntArray = error("kZig intrinsic")
