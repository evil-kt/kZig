package blocking
import kzig.*

external fun prepare_input(): Int
external fun input_done(): Int

@CExport fun collect_during_input(): Int = GlobalGC.collect()

fun main(): Int {
    if (prepare_input() != 0) return 1
    val line = GlobalMemory { readln() }
    LocalGC.collect()
    GlobalGC.collect()
    val ended = readlnOrNull()
    val fallback = try { readln() } catch (_: RuntimeException) { "eof" }
    if (input_done() != 0 || ended != null || fallback != "eof") return 2
    println(line)
    return 0
}
