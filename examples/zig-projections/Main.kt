import zig.native.stats.*
import zig.types.*

fun main() {
    val output: Ptr<Int> = counter()
    val values: ZigArray<Int, N3> = zigArrayOf(10, 12, 20)
    val result: ZigResult<Int, Failure> = add(values, output)
    println(result.getOrDefault(0))
    println(add(zigArrayOf(-1, 0, 0), output).getOrElse { error ->
        when (error) {
            Failure.Empty -> -1
            Failure.Negative -> -2
        }
    })
    println(output.value)
}
