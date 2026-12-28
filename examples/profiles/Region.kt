import kzig.CExport
import kzig.arena

class Input(val value: Int)

@CExport
fun compute(n: Int) = arena {
    val input = Input(n)
    input.value + 2
}
