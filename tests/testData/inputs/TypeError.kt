package sample

@Target(AnnotationTarget.FUNCTION)
annotation class CExport

@CExport
fun wrong(x: Int): Int = "not an int"
