import demo.calls.*
import zig.native.bridge.exercise

fun main() {
    val original = Secondary()
    println(original.value)
    steps = 0
    println(Counter(true).value)
    println(steps)
    println(kotlinErased(42))
    println(exercise().getOrThrow())
}
