#include "handleviews.h"
#include <stdio.h>

int main(void) {
    for (int n = 0; n < 6; ++n) {
        int ok = handle_views(n, false);
        if (ok != 42 || kzig_last_error() != 0) return 1;
        if (handle_collect() != 1) return 2;
        int expired = handle_views(n, true);
        if (expired != 0 || kzig_last_error() != 5) {
            printf("path=%d expired=%d error=%u\n", n, expired, kzig_last_error());
            return 3;
        }
        if (handle_collect() != 1) return 4;
    }
    if (replace_root() != 42 || kzig_last_error()) return 5;
    if (handle_collect() != 2) return 6;
    if (replace_slot() != 42 || kzig_last_error()) return 7;
    if (borrow_after_call() != 42 || kzig_last_error()) return 8;
    if (handle_collect() != 1) return 9;
    return 0;
}
