import kzig.*

@CExport
fun isolated_chain(n: Int): Int = arena(strict = true, capacity = 4096) {
    val inner = IllegalArgumentException("value")
    val problem = RuntimeException("wrapper", inner)
    if (problem.cause === inner) n else 0
}

@CExport
@NoAlloc
@NoThrow
fun assert_checked(n: Int): Int {
    return try {
        assert(n > 0) { "positive" }
        n
    } catch (e: Error) {
        -1
    }
}

@CExport
fun assert_uncaught(n: Int): Int {
    assert(n != 0)
    return n
}
