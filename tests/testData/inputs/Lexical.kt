package lifetime
import kzig.*
data class P(var n: Int)
private fun field(p: Ref<P>) = Ref(p.n)
private fun returned(): Ref<Int> {
    var temp = P(42)
    return field(Ref(temp))
}

@CExport
fun interior_return(): Int {
    val r = returned()
    LocalGC.collect()
    return r.value
}

@CExport fun branch(n:Int):Int {
  val r = if(n > 0) {
    var p = P(41)
    Ref(p)
  } else {
    var p = P(2)
    Ref(p)
  }
  r.n++
  return r.n
}
@CExport fun loopvar(n:Int):Int {
    var p = P(0)
    var saved = Ref(p)
    for (i in 1..n) {
        var candidate = P(i)
        saved = Ref(candidate)
    }
    return saved.n
}

private fun delayed(n: Int): Ref<P> {
    var p: P
    if (n > 0) p = P(n) else p = P(-n)
    val r = Ref(p)
    p = P(p.n + 1)
    return r
}

@CExport
fun after(n: Int): Int {
    val r = delayed(n)
    LocalGC.collect()
    return r.n
}
