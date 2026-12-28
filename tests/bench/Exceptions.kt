package bench
import kzig.CExport

external fun should_fail(n: Int): Boolean
external fun finalized(depth: Int)

private fun dive(n: Int, depth: Int): Int {
    try {
        if (depth == 0) {
            if (should_fail(n)) throw IllegalArgumentException()
            return n
        }
        return dive(n, depth - 1) + 1
    } finally {
        finalized(depth)
    }
}

@CExport
fun kzig_path(n: Int, depth: Int): Int = try {
    dive(n, depth)
} catch (e: IllegalArgumentException) {
    -1
}
