#include "boundary.h"
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>

_Static_assert(sizeof(K_Pixel) == 16, "C record size");
_Static_assert(offsetof(K_Pixel, a) == 0 && offsetof(K_Pixel, c) == 2, "narrow fields");
_Static_assert(offsetof(K_Pixel, rgb) == 4 && offsetof(K_Pixel, serial) == 8, "wide fields");

int main(void) {
    uint64_t x = UINT64_C(0xa632017cf51209f1);
    for (unsigned i=0; i<4096; i++) {
        x = x*UINT64_C(6364136223846793005)+UINT64_C(1442695040888963407);
        uint8_t u8=(uint8_t)x;
        uint16_t u16=(uint16_t)(x>>8);
        uint32_t u32=(uint32_t)x, top=(uint32_t)(x>>32);
        K_Pixel pixel=buildPixel(u8,u16,u32,x);
        if (pixel.a!=u8 || pixel.c!=u16 || pixel.rgb!=u32 || pixel.serial!=x ||
            widen(u32)!=(uint64_t)u32 || asBits(x)!=(u32^top) ||
            unsignedCompare(u32,top)!=(u32>top)-(u32<top) ||
            high(u8,u16)!=(((uint32_t)u8<<16)|u16)) {
            fprintf(stderr, "unsigned ABI mismatch at %u\n", i);
            return EXIT_FAILURE;
        }
    }
    puts("PASS 4096");
    return EXIT_SUCCESS;
}
