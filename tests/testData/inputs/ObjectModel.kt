package objectmodel

import kzig.*

interface Score { fun score(): Int }
class First(val n: Int) : Score { override fun score() = n }
class Second(val n: Int) : Score { override fun score() = -n }
data class Boxed(val n: Int) : Score { override fun score() = n + 1 }
data class Generic<T : Score>(val member: T)
data class Concrete(val member: First)
data class Erased(val member: Any?)
data class Viewed(val member: Score)
class Owner(val member: Any)

@NoAlloc @NoThrow
private fun erase(value: First): Any = value

private fun score(value: Score) = value.score()
private fun get(value: Any?): Int = when (value) {
    is First -> 1
    is Second -> 2
    is Boxed -> 3
    is Int -> 4
    is Byte -> 5
    is Boolean -> 6
    is String -> 7
    is IntArray -> 8
    null -> 0
    else -> -1
}

@CExport
fun exercise_objects(n: Int): Int {
    val a = First(n)
    val b = Second(n)
    val x = Boxed(n)
    val i = intArrayOf(n)
    val data = arrayOf<Any?>(null, erase(a), b, x, n, n.toByte(), true, "kZig", i)
    LocalGC.collect()
    for (index in data.indices) if (get(data[index]) != index) return -1
    if (data[1] !== a || data[2] !== b || data[8] !== i) return -2
    if (score(data[1] as Score) != n || score(data[2] as Score) != -n) return -3
    if (score(data[3] as Score) != n + 1 || (data[1] as? Second) != null) return -4
    if ((data[8] as IntArray)[0] != n || (data[7] as String) != "kZig") return -5
    if (data[1] == data[2] || data[3] != (Boxed(n) as Any)) return -6
    if (elementStride(arrayOf(Erased(a))) != 8 || elementStride(arrayOf(Viewed(b))) != 8) return -7
    return 42
}

// Exactly one 8-byte object and a 48-byte sequence descriptor. Both
// concrete and erased members must fit 121 aliases in the remaining bytes.
@CExport fun concrete_limit(n: Int) = arena(strict = true, capacity = 1024) {
    val item = First(2)
    val items = Array(n) { Concrete(item) }
    items.fold(0) { sum, x -> sum + x.member.n }
}

@CExport fun erased_limit(n: Int) = arena(strict = true, capacity = 1024) {
    val item = First(2)
    val items = Array(n) { Generic(item) }
    items.fold(0) { sum, x -> sum + x.member.n }
}

@CExport fun object_snapshot(n: Int): Int {
    val x = First(n)
    return arena(input = x) { copy ->
        val value: Any = copy
        if (value is First) score(value) else -1
    }
}

@CExport fun manual_object(n: Int): Int {
    val owner = SelfHostMemory.alloc(First(n))
    val value: Any = owner.value
    val result = if (value is First) score(value) else -1
    SelfHostMemory.free(owner)
    return result
}

private fun transferred(n: Int): Any {
    val owner = GlobalMemory { Owner(Second(n)) }
    val root = GlobalMemory.root(owner)
    val result = root.member
    GlobalMemory.release(root)
    return result
}

@CExport fun shared_object(n: Int): Int {
    val item = transferred(n)
    LocalGC.collect()
    GlobalGC.collect()
    if (get(item) != 2) return -1
    return score(item as Score)
}

@CExport fun collect_objects() = GlobalGC.collect()
