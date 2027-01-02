import kzig.*
import zig.types.*
import zig.native.events.*

class Box(var value: Int)
class ListenerBox(val handler: ZigClosure<(Int) -> Int>)

fun register(seed: Int) {
    var count = seed
    val box = Box(1)
    val same = box
    val values = intArrayOf(0, 1)
    val action = zigClosure { n: Int ->
        count += n
        box.value += values[1]
        count + same.value
    }
    println(action(1))
    println(count)
    val holder = ListenerBox(action.retain())
    action.release()
    save(holder.handler)
    holder.handler.release()
    try {
        action(99)
    } catch (e: IllegalStateException) {
        println(17)
    }
}

fun main() {
    register(35)
    LocalGC.collect()
    GlobalGC.collect()
    println(fire(3))
    println(fireOnThread(-1))
    println(drop())
    GlobalGC.collect()
    println(GlobalGC.live())
}
