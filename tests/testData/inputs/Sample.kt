package sample

@Target(AnnotationTarget.FUNCTION)
annotation class CExport

external fun c_twice(x: Int): Int

@CExport
fun kt_add(a: Int, b: Int): Int = a + b

@CExport
fun kt_call_c(x: Int): Int = c_twice(x)
