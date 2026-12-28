import kzig.CExport

class Input(val value: Int)

@CExport
fun compute(n: Int): Int {
    val input = Input(n)
    return input.value + 2
}
