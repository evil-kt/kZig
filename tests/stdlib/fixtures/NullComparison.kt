import kzig.CExport
private fun <T> absent(value: T): Boolean = value == null
@CExport fun missing(n: Int): Boolean = absent(n)
