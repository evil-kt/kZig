package firmware

import kzig.CExport

external fun kz_pool_probe(bytes: Int, seed: Int): Int

/** Zero asks the UEFI adapter to return EFI_SUCCESS. */
@CExport
fun kz_efi_main(revision: Int): Int {
    if ((revision ushr 16) < 2) return 1
    if (kz_pool_probe(128, 40) != 42) return 2
    return 0
}
