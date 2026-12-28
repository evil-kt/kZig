package buffers
import kzig.*

@CStruct data class Entry(val tag: Byte, var n: Int, val flags: Byte)
class Outer(val n: Int)

@NoEscape external fun adjust(@CBuffer entries: Array<Entry>, @CBuffer @CReadOnly delta: IntArray, offset: Int): Int
@NoEscape external fun read_value(x: Int): Int
@Isolated external fun sum_values(@CReadOnly @CBuffer nums: IntArray): Int

@CExport
fun during_borrow(): Int {
    LocalGC.collect()
    GlobalGC.collect()
    return 42
}

@CExport
fun borrow_arrays(n: Int): Int {
    val data = GlobalMemory { Array(2) { i -> Entry(1, n + i, 4) } }
    val arg = GlobalMemory { Outer(1) }
    if (read_value(arg.n) != 1) return -1
    if (adjust(data, intArrayOf(1, 2), arg.n) != 2) return -2
    LocalGC.collect()
    GlobalGC.collect()
    if (data[0].n != n + 2 || data[1].n != n + 4) return -3
    if (adjust(emptyArray<Entry>(), IntArray(0), 0) != 0) return -4
    return data[0].n
}

@CExport
fun copy_list(): Int {
    val values = ArrayList<Entry>(1)
    values.add(Entry(1, 40, 4))
    values.add(Entry(1, 41, 4))
    val copied = values.toTypedArray()
    val added = listOf(1, 2).toIntArray()
    if (adjust(copied, added, 1) != 2 || values[0].n != 40) return -1
    return copied[0].n
}

@CExport
fun sum_in_arena(n: Int): Int = arena(strict = true) {
    val nums = intArrayOf(n, 2)
    sum_values(nums)
}
