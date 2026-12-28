#include "boundary.h"
#include <stddef.h>
static_assert(sizeof(K_Pixel)==16);
static_assert(offsetof(K_Pixel, serial)==8);
static_assert(offsetof(K_Pixel, rgb)==4);
static_assert(offsetof(K_Pixel, c)==2);
static_assert(offsetof(K_Pixel, a)==0);
int main() {
    auto pixel=buildPixel(255,65535,0xffffffffu,0xffffffffffffffffull);
    return pixel.a!=255 || pixel.c!=65535 || widen(pixel.rgb)!=0xffffffffull || high(pixel.a,pixel.c)!=0xffffffu;
}
