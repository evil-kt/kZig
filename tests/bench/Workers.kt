@file:OptIn(kzig.ExperimentalWorkers::class)
package workerbench
import kzig.*

private fun compute(seed: Int, n: Int): Int {
    var x = seed
    for (i in 0 until n) {
        x = x * 1664525 + 1013904223
        x = x xor (x ushr 7)
    }
    return x
}

@CExport
fun serial(count: Int, steps: Int, base: Int) = IntArray(count) { compute(base + it, steps) }.sum()

@CExport
fun parallel(count: Int, steps: Int, base: Int) = parallelInt(count) { compute(base + it, steps) }.sum()
