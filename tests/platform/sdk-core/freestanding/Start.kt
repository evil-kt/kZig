import kzig.CExport

external fun kz_alloc(bytes: Int): Int
external fun kz_write(offset: Int, value: Int)
external fun kz_read(offset: Int): Int
external fun kz_failure(code: Int)

@CExport
fun kz_start(): Int {
    val slot = kz_alloc(1)
    if (slot < 0) return 1
    kz_write(slot, 40)
    if (mix(kz_read(slot), slot + 7) != 42) {
        kz_failure(2)
        return 2
    }
    return 0
}
