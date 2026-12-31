#include "sharing.h"
#include <stdio.h>
int main(void) {
    for (int n = 0; n < 256; n++) {
        for (int flag = 0; flag < 2; flag++) {
            int got = select_value(n, flag);
            if (got != n + (flag ? 5 : 2) || kzig_last_error()) {
                fprintf(stderr, "n=%d flag=%d got=%d error=%u\n", n, flag, got, kzig_last_error());
                return 1;
            }
        }
        if (read_sequence(n) != 2 * n + 1 || kzig_last_error()) return 2;
    }
    return 0;
}
