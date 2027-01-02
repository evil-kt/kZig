import kzig.Ref
import zig.batch.*

fun main() {
    var counter = 41
    val jobs = arrayOf(Job(State.ready, Ref(counter)), Job(State(253u), Ref(counter)))
    val snapshot = process(jobs)
    println(counter)
    println(jobs[0].state.name ?: "unknown")
    println(snapshot[1].state.rawValue.toInt())
    println(snapshot[1].state.isKnown)
}
