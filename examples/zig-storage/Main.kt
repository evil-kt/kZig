import kzig.Ref
import zig.buffers.*

fun main() {
    val pair = intArrayOf(19, 20)
    increment(pair)
    val copy = reverse(pair)
    double(Ref(pair[1]))
    println(pair[1])
    println(copy[0])
    val text = "你好，Zig"
    println(byteCount(text).toInt())
    println(prefix(text, 2uL))
}
