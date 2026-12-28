package shadow

import kzig.CExport

data class Pair(val left: Int, val right: Int)

@CExport fun a(x: Int) = Pair(x, x).left + 1
@CExport fun b(y: Int) = a(y) + 1
@CExport fun result(x: Int) = b(x)
@CExport fun count(x: Int) = result(x)
@CExport fun sum(`int`: Int, arg0: Int) = `int` + arg0
