class InputError(message: String) : IllegalArgumentException(message)
class Fixed : RuntimeException("fixed")

private fun begin(n: Int) {
    if (n < 0) throw Fixed()
    if (n == 0) throw InputError("zero")
    val prefix = "field #$n"
    throw InputError("$prefix not found")
}

private fun recover(n: Int): String {
    val before = "start"
    var counter = 0
    try {
        try {
            begin(n)
        } catch (failure: InputError) {
            val a = "temporary-$n"
            if (a.length < 1) return "wrong"
            throw failure
        } finally {
            val text = "cleanup-$n"
            counter += text.length
        }
    } catch (failure: IllegalArgumentException) {
        val work = "handled-$n"
        return "$work $counter ${failure.message}"
    } catch (failure: Throwable) {
        return failure.message ?: before
    }
    return "wrong"
}

private fun explicitMessage(message: String?): String {
    return try { throw IllegalArgumentException(message) } catch (e: Exception) {
        e.message ?: "absent"
    }
}

fun main() {
    for (n in -1..4) println(recover(n))
    println(explicitMessage(null))
    println(explicitMessage(""))
    println(explicitMessage("🍧"))
    println(try { error("failed") } catch (e: IllegalStateException) { e.message })
}
