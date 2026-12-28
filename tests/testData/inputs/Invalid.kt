package sample

@Target(AnnotationTarget.FUNCTION)
annotation class CExport

@CExport
fun invalid(x: Int?): Int = 1
