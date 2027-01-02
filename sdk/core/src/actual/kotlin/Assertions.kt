package kotlin

// Assertions have the same semantics in every optimization mode. The
// callback is inlined at the failure site and must not run on success.
@Suppress("NOTHING_TO_INLINE")
public actual inline fun assert(value: Boolean) {
    if (!value) throw AssertionError("Assertion failed")
}

public actual inline fun assert(value: Boolean, lazyMessage: () -> Any) {
    if (!value) throw AssertionError(lazyMessage())
}
