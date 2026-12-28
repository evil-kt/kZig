package trace
import kzig.*

private fun leaf(n: Int): Int {
    if (n != 0) throw IllegalStateException("failure #$n")
    return 42
}

private fun middle(n: Int): Int {
    return try {
        leaf(n)
    } catch (e: Exception) {
        throw e
    } finally {
        LocalGC.collect()
    }
}

private fun deep(depth: Int): Int = if (depth == 0) leaf(-1) else deep(depth - 1)

@CExport
fun trace_check(n: Int): Int = middle(n)

@CExport
fun trace_depth(n: Int): Int = deep(n)

@CExport
fun trace_strict(n: Int): Int = arena(strict = true) { 42 / n }
