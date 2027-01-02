package demo.objects

class Counter(var value: Int)
class Other(val n: Int)

fun create(n: Int) = Counter(n)
fun add(c: Counter, n: Int) { c.value += n }
fun read(c: Counter) = c.value
fun alias(c: Counter) = c
fun maybe(c: Counter?): Counter? = c
fun divide(c: Counter, n: Int) = c.value / n
fun label(c: Counter) = "counter " + c.value
fun length(s: String) = s.length
fun samples(c: Counter) = intArrayOf(c.value, 3)
fun first(a: IntArray) = a[0]
