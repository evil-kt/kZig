package sample

@Target(AnnotationTarget.FUNCTION)
annotation class CExport

@CExport
fun affine(first: Int, second: Int): Int = (first - second) * 3
