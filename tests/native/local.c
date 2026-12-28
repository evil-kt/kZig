#include "local.h"
#include <stdio.h>

int main(void) {
    for (int i = 0; i < 3; ++i) {
        int32_t n = roots();
        if (n != 42 || kzig_last_error()) {
            fprintf(stderr, "root check %d, exception %u\n", n, kzig_last_error());
            return 1;
        }
    }
    if (many(43) != 42 || kzig_last_error()) return 2;
    return 0;
}
