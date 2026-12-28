import kzig.CExport

external fun kz_pool_probe(bytes: Int, seed: Int): Int

@CExport
fun kz_efi_main(revision: Int): Int {
    if ((revision ushr 16) < 2) return 1
    val value = kz_pool_probe(128, 38)
    return if (mix(value, revision) == 42) 0 else 2
}
