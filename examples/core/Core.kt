import kzig.*

/** Primitive operations can compile with --sdk=core --no-runtime. */
@CExport
fun mix(value: Int, distance: Int): Int =
    value.rotateLeft(distance).countOneBits() + maxOf(value, 0)
