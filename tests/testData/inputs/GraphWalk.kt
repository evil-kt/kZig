// Common JVM and kZig object semantics. Each output fingerprints every
// slot, a bounded walk through aliases and cycles, and a recent object list.
class Cell(val id: Int, var number: Int, var next: Cell?)
class Generator(var state: Int) {
    fun next(): Int {
        var x = state
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        state = x
        return x
    }
}

private fun pending(id: Int, value: Int, next: Cell?, random: Generator): Cell {
    return try {
        if (value < 0) throw IllegalArgumentException()
        Cell(id, value, next)
    } catch (_: IllegalArgumentException) {
        Cell(id, -value, next)
    } finally {
        Cell(-1, random.next(), null)
    }
}

private fun checksum(nodes: Array<Cell?>, history: ArrayList<Cell>): Long {
    var sum = 19L
    for (cell in nodes) {
        var current = cell
        for (i in 0 until 6) {
            val p = current ?: break
            sum = sum * 31L + p.id.toLong() * 7L + p.number.toLong()
            if (p.next === cell) sum += 3L
            current = p.next
        }
        sum = sum * 19L + (cell?.number ?: 1).toLong()
    }
    for (p in history) sum = sum * 37L + (p.next?.id ?: p.id).toLong()
    return sum
}

private fun run(seed: Int) {
    val random = Generator(seed)
    val nodes = arrayOfNulls<Cell>(64)
    val history = ArrayList<Cell>(0)
    var cursor = 0
    for (round in 0 until 4096) {
        val a = random.next() and 63
        val b = random.next() and 63
        val x = nodes[a]
        val y = nodes[b]
        when (random.next() and 7) {
            0 -> nodes[a] = Cell(round, random.next(), y)
            1 -> nodes[a] = y
            2 -> nodes[a] = y?.next
            3 -> if (x != null) x.next = y
            4 -> if (x != null) x.number = (y?.number ?: 0) + random.next()
            5 -> nodes[a] = pending(round, random.next(), y, random)
            6 -> if (x != null) {
                if (history.size < 32) history.add(x)
                else history[cursor and 31] = x
                cursor++
            }
            else -> if (history.size > 0) nodes[a] = history[b % history.size]
        }
        if ((round and 31) == 31) println(checksum(nodes, history))
    }
}

fun main() {
    run(1)
    run(42)
    run(-1288367)
    run(Int.MAX_VALUE)
}
