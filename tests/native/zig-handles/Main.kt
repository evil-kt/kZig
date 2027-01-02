import zig.native.bridge.roundtrip

fun main() {
    val roots = intArrayOf(40)
    println(roundtrip(roots[0]))
    println(roots[0])
}
