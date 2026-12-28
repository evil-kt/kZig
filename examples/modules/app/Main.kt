package example

import kzig.CExport
import math.sumEven

@CExport
fun answer(n: Int): Int = if (n > 0) sumEven(n) else 0
