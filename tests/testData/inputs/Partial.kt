package partial

import kzig.*

interface Op { fun score(): Int; fun finish(x: Int): Int }
data class Left(val n: Int) : Op {
    override fun score() = n
    override fun finish(x: Int) = x + 11
}
data class Right(val n: Int) : Op {
    override fun score() = n + 1
    override fun finish(x: Int) = x - 13
}
data class Third(val n: Int) : Op {
    override fun score() = n - 1
    override fun finish(x: Int) = x + 17
}

@NoAlloc @NoThrow @NoBlock @NoShared
fun <T : Op> bounded(item: T): Int {
    var x = item.score()
    var i = 0
    while (i < 5 && x > 0) {
        x = (x xor (x ushr 8)) * 17 + 5
        i++
    }
    return item.finish(x)
}

fun <T : Op> once(item: T): Int {
    var x = item.score()
    var i = 0
    do {
        x = (x xor (x ushr 10)) * 31 + 1
        i++
    } while (i < 3)
    return x
}

fun <T : Op> linear(item: T) = ((((((item.score()*3+1)*3+2)*3+3)*3+4)*3+5)*3+6)

fun <T : Op> branch(item: T): Int {
    val x = item.score()
    return if (x > 0) (x*3+2)*5+7 else (x*7+5)*3+2
}

class Counter(var calls: Int)
interface Input { fun next(): Int }
class ReadA(val c: Counter, val n: Int) : Input {
    override fun next(): Int { c.calls++; return n }
}
class ReadB(val c: Counter, val n: Int) : Input {
    override fun next(): Int { c.calls++; return n+1 }
}
class ReadC(val c: Counter, val n: Int) : Input {
    override fun next(): Int { c.calls++; return n-1 }
}
fun <T : Input> check(item: T) = (((((item.next()*31+1)*31+2)*31+3)*31+4)*31+5)

@CExport fun exercise(n: Int): Int {
    val a=Left(n)
    val b=Right(n)
    val c=Third(n)
    return bounded(a) + bounded(b) + bounded(c) +
        once(a) + once(b) + once(c) +
        linear(a) + linear(b) + linear(c) +
        branch(a) + branch(b) + branch(c)
}

@CExport fun effects(n: Int): Int {
    val counter=Counter(0)
    val value=check(ReadA(counter,n)) + check(ReadB(counter,n)) + check(ReadC(counter,n))
    return if(counter.calls==3) value else -1
}
