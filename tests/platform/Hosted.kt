package hosted

import kzig.*

@CStruct data class Frame(val id: Int, val size: Long, val tag: Byte)
data class Request(val input: Frame, val text: String?, val fallback: Int?)
data class Pairing(val tag: Byte, val field: Request?)

@CExport
fun check_frame(packet: Frame) = packet.size + packet.id.toLong()

fun main(args: Array<String>) {
    val text: String? = if (args.size == 0) null else args[0]
    val input = Request(Frame(2, 40L, 1), text, null)
    val pair = Pairing(1, input)
    LocalGC.collect()
    val value = pair.field?.text?.trim()?.toIntOrNull() ?: check_frame(input.input).toInt()
    println("hosted $value")
}
