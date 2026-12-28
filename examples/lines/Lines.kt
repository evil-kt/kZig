package lines

fun main(args: Array<String>) {
    val scale = if (args.size > 0) args[0].toLong() else 1L
    var valid = 0
    var skipped = 0
    var sum = 0L
    while (true) {
        val line = readlnOrNull() ?: break
        val input = line.trim()
        if (input.isEmpty()) continue
        val value = input.toLongOrNull()
        if (value == null) skipped++ else {
            sum += value * scale
            valid++
        }
    }
    println("count=$valid skipped=$skipped sum=$sum")
}
