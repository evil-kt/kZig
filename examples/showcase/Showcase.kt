package example.snapshot

import kzig.*

data class Position(var x: Int, var y: Int)
@CStruct data class Record(val id: Int, val position: Position)
class Entity(val id: Int, var position: Position)
data class Inputs(val first: Entity, val alias: Entity)
data class Channel(val delta: Int, var observed: Int)

private fun update(input: Entity, channel: SelfHostMemoryRef<Channel>): Entity {
    return arena(input = Inputs(input, input), capacity = 1024) { local ->
        val x = Ref(local.first.position.x)
        x.value += channel.delta
        channel.observed = local.alias.position.x
        ArenaComplete(local.alias)
    }.complete { item ->
        Entity(item.id, Position(item.position.x, item.position.y))
    }
}

fun main(args: Array<String>): Int {
    val start = if (args.size > 0) args[0].toInt() else 40
    val delta = if (args.size > 1) args[1].toInt() else 2
    val original = GlobalMemory { Entity(7, Position(start, 9)) }
    val root = GlobalMemory.root(original)
    try {
        val channel = SelfHostMemory.alloc(Channel(delta, 0))
        try {
            val result = update(root.value, channel)
            LocalGC.collect()
            GlobalGC.collect()
            println("source = ${Record(original.id, original.position)}")
            println("channel = ${channel.observed}")
            println("result = ${Record(result.id, result.position)}")
            if (original === result || original.position.x != start) return 1
            if (result.position.x != channel.observed || channel.observed != start + delta) return 2
        } finally {
            SelfHostMemory.free(channel)
        }
    } finally {
        GlobalMemory.release(root)
    }
    return 0
}
