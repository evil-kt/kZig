package text
import kzig.*

@CExport
fun unicode(): Int {
    val empty = ""
    val emoji = "😀"
    val source = empty + emoji + "\u0000" + "猫"
    if (source.length != 4 || empty.length != 0) return -1
    if (source[0].code != 0xd83d || source[1].code != 0xde00 || source[2].code != 0) return -2
    val chars = source.toCharArray()
    chars[3] = 'A'
    val copy = chars.concatToString()
    if (source[3] != '猫' || copy != "😀\u0000A") return -3
    if (source.substring(0, 2) != emoji) return -4
    val interpolated = "x=$emoji"
    return if (interpolated.length == 4) 42 else -5
}

@CExport
fun round_utf8(input: Long, len: Int, output: Long, capacity: Int): Int {
    val text = readUtf8(input, len)
    return writeUtf8(text + "!", output, capacity)
}
