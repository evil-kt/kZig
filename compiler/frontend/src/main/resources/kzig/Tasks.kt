package kzig.experimental

/** Experimental, thread-bound. Only lexical val handles are accepted. */
class IntTask internal constructor() {
    fun resume(): Boolean = error("kZig intrinsic")
    fun cancel(): Boolean = error("kZig intrinsic")
    fun result(): Int = error("kZig intrinsic")
}

fun task(block: suspend () -> Int): IntTask = error("kZig intrinsic")
suspend fun yieldNow(): Unit = error("kZig intrinsic")
