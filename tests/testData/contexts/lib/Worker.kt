package worker

class Input(val n: Int)
data class Token(val n: Int)

private fun readBox(x: Any): Int = if (x is Token) x.n else -1

fun work(n: Int): Int {
    val objects = ArrayList<Input>(1)
    for (i in 0..5) objects.add(Input(n + i))
    val boxed: Any = Token(objects[5].n)
    val text = "n=$n"
    return readBox(boxed) + text.length
}
