package flat
import kzig.*

@CStruct data class A(var x:Byte, var y:Int)
@CStruct data class B(var a:A, var z:Byte)
data class Original(var b:B, var flag:Byte)
@MustAuto @MaxSize(12) data class Shallow(@Inline(1) var b:B, var flag:Byte)
@MustAuto @MaxSize(8) data class Deep(@Inline var b:B, var flag:Byte)

private fun a(n:Int) = A(1,n)
private fun b(n:Int) = B(a(n),2)
private fun observe(x:B) = x.a.y + x.z + x.a.x
private fun update(x:Ref<A>) { x.y++ }
private fun updateInt(x:Ref<Int>) { x.value += 2 }

@CExport fun layouts(n:Int): Int {
    var deep=Deep(b(n),3)
    var shallow=Shallow(deep.b,3)
    val before=deep.b
    deep.b.a.y++
    updateInt(Ref(deep.b.a.y))
    update(Ref(shallow.b.a))
    if (deep.b.a.y!=n+3 || shallow.b.a.y!=n+1 || before.a.y!=n) return -1
    deep.b=shallow.b
    deep.b.a=a(11)
    if (deep.flag.toInt()!=3 || deep.b.z.toInt()!=2 || observe(deep.b)!=14) return -2
    val copy=deep.copy(flag=7)
    if (copy.b!=deep.b || copy==deep || copy.copy()!=copy) return -3
    val items=Array(4){Deep(b(it),3)}
    items[2].b.a.y++
    items[1].b=items[2].b
    if(items[1].b.a.y!=3 || items[2].b.a.y!=3) return -4
    return elementStride(items)*10000+elementStride(arrayOf(shallow))*100+elementStride(arrayOf(Original(b(n),1)))
}
@CExport fun first(row: B):Int = Deep(row, 3).b.a.y
@CExport fun materialize(n:Int):B = Deep(b(n),3).b

@ValueInterface interface Payload
data class Point(var x: Int, var y:Int) : Payload {
    fun add(n:Int) { x+=n; y++ }
    fun change(n:Int): Int {
        add(n)
        if(n<0) throw IllegalArgumentException()
        return x+y
    }
}
@MaxSize(16) data class Packet<@MaxSize(8) T:Payload>(@Inline var value:T,val version:Long)
class Counter(var n:Int)
data class Child(val owner:Counter, var score:Int)
data class GCRow(@Inline var child:Child,val version:Int)

@CExport fun methods(n:Int):Int {
    var r=Packet(Point(10,20), 17L)
    try { r.value.change(-2) } catch(e: IllegalArgumentException) { }
    if (r.value.x!=8 || r.value.y!=21 || r.version!=17L) return -1
    val result=r.value.change(n)
    return result
}
private fun store(n:Int)=arrayOf(GCRow(Child(Counter(n),1),2))

@CExport fun survive(n:Int): Int {
    val items=store(n)
    LocalGC.collect()
    val item=items[0]
    val copied=arena(input=item){ it.child.owner.n+it.child.score+it.version }
    return copied
}
@CExport fun bounded(n:Int)=arena(strict=true,capacity=1024){
    val items=Array(n){Deep(b(it),3)}
    items.fold(0){s, r -> s+r.b.a.y}
}

data class Stamp(val n:Int, val counter:Counter) {
    init { counter.n++ }
}
data class Wrapped(@Inline var stamp:Stamp, val check:Int)
private fun replace(steps:Counter):Stamp {
    steps.n++
    return Stamp(2,steps)
}

@CExport fun once(): Int {
    val steps=Counter(0)
    var row=Wrapped(Stamp(1,steps),11)
    val original=row.stamp
    row.stamp=replace(steps)
    val copy=row.copy()
    if (steps.n!=3 || original.n!=1 || copy.stamp.n!=2 || copy.check!=11) return -1
    return 42
}
