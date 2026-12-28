#include "scalars.h"
#include <math.h>

int main(void) {
    if (longAdd(INT64_MAX, 1) != INT64_MIN) return 1;
    if (longDiv(INT64_MIN, -1) != INT64_MIN || kzig_last_error()) return 2;
    if (longDiv(-7, 2) != -3 || longRem(-7, 2) != -1) return 3;
    if (longRem(INT64_MIN, -1) != 0 || kzig_last_error()) return 4;
    if (longDiv(3, 0) || kzig_last_error() != 6) return 5;
    if (small(-128, 10) != -118 || less(INT64_MAX, 42)) return 6;
    if (product(-1.5f, 2.0f) != -3.0f || mixed(20.5, 2) != 22.5) return 7;
    if (uShift(-1, 65) != INT64_MAX || uShift(-1, -1) != 1) return 8;
    if (charCode(0xffff) != 65535 || toChar(-1) != 0xffff) return 9;
    if (boundary() != INT64_MIN || max() != INT32_MAX || !odd(-3)) return 10;
    if (cast(0x80) != -128 || cast(0x100) != 0) return 11;
    if (convert(NAN) != 0 || convert(-INFINITY) != INT32_MIN || convert(INFINITY) != INT32_MAX) return 12;
    if (convert(-41.9) != -41 || toLong(1e30) != INT64_MAX || toLong(-1e30) != INT64_MIN) return 13;
    if (widen(1.25f) != 1.25 || intToFloat(-123) != -123.0f) return 14;
    if (negate(INT64_MIN) != INT64_MIN || !signbit(unary(0.0f))) return 15;
    if (!isinf(doubleDiv(1, 0)) || !isnan(doubleDiv(0, 0))) return 16;
    if (floatLt(NAN, 1) || floatingEq(NAN, NAN) || !floatingEq(-0.0f, 0.0f)) return 17;
    if (!both(true, true) || both(false, true)) return 18;
    if (primitiveName(2, 40) != 42) return 19;
    return 0;
}
