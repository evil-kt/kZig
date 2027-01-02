import zig.native.events.*
import zig.types.*

fun install(seed: Int) {
    var count = seed
    val listener = zigClosure { n: Int ->
        count += n
        count
    }
    try {
        register(listener).getOrThrow()
    } finally {
        listener.release()
    }
}

fun main() {
    install(40)
    println(dispatch(2).getOrThrow())
}
