// Native intrinsic signature used only by the separate KLIB serializer.
// Registration is confined to the synthetic builtins module. Only verified
// source-equivalent output can subsequently be read from this cache.
package kotlin

@Suppress("UNUSED_PARAMETER")
public inline fun <R> synchronized(lock: Any, block: () -> R): R = error("kZig intrinsic")

// The Web KLIB lacks this native error. K2/JVM and the SDK already resolve
// it, including catch sites around a Zig buffer allocation.
public open class OutOfMemoryError : Error {
    public constructor() : super()
    public constructor(message: String?) : super(message)
}
