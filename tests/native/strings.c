#include "strings.h"
#include <stdint.h>
#include <string.h>

int main(void) {
    const uint8_t input[] = {0xf0, 0x9f, 0x98, 0x80, 0, 0xe7, 0x8c, 0xab};
    uint8_t output[12];
    const int64_t src = (int64_t)(intptr_t)input;
    const int64_t dst = (int64_t)(intptr_t)output;
    if (unicode() != 42 || kzig_last_error()) return 1;
    memset(output, 0xa5, sizeof output);
    if (round_utf8(src, sizeof input, dst, 9) != 9 || kzig_last_error()) return 2;
    if (memcmp(input, output, sizeof input) || output[8] != '!' || output[9] != 0xa5) return 3;
    memset(output, 0xa5, sizeof output);
    if (round_utf8(src, sizeof input, dst, 8) != 0 || !kzig_last_error()) return 4;
    if (round_utf8(src, 3, dst, sizeof output) != 0 || kzig_last_error() != 4) return 5;
    if (round_utf8(0, 1, dst, sizeof output) != 0 || kzig_last_error() != 4) return 6;
    for (size_t i = 0; i < sizeof output; ++i) if (output[i] != 0xa5) return 7;
    if (round_utf8(0, 0, dst, sizeof output) != 1 || kzig_last_error()) return 8;
    if (output[0] != '!' || output[1] != 0xa5) return 9;
    return 0;
}
