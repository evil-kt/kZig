import demo.api.*
import zig.native.bridge.runApi

fun main() {
    val c = Counter(40)
    val box = Box(20)
    println(box.replace(41))
    println(c.echo(box.value))
    println(runApi().getOrThrow())
}
