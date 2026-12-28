package bare

import kzig.CExport

external fun kz_alloc(bytes: Int): Int
external fun kz_write(offset: Int, value: Int)
external fun kz_read(offset: Int): Int
external fun kz_failure(code: Int)

@CExport
fun kz_start(): Int {
    val slot = kz_alloc(2)
    if (slot < 0) {
        kz_failure(1)
        return 1
    }
    kz_write(slot, 40)
    kz_write(slot + 1, 2)
    if (kz_read(slot) + kz_read(slot + 1) != 42) {
        kz_failure(2)
        return 2
    }
    return 0
}
