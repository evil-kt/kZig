package initcases

import kzig.*
external fun tick(n:Int):Int
class Counter(seed:Int) {
    var n = seed + 1
    init { n += tick(2) }
    var next: Counter? = null
    val doubled = n * 2
    fun inc() { n++ }
}

data class Item(val x:Int) {
    var extra = x + tick(3)
    val triple:Int
    init { triple = extra * 3 }
}

@CExport fun init(n:Int):Int {
 val counter = Counter(tick(n))
 val a = Item(counter.n)
 var b = a
 b.extra++
 val c = b.copy(x = 10)
 return a.triple + b.extra + c.extra
}
