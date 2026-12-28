#include "sharedvalues.h"
#include <stdio.h>

int main(void) {
    int failures = 0;
    for (int i = 0; i < 16; ++i) {
        int l = literal(), code = kzig_last_error(), a = clean();
        int text = transfer_text(), b = clean();
        int box = transfer_box(), c = clean();
        if (transfer_field() != 42 || kzig_last_error() || clean() != 1) return 2;
        if (l != 9 || code || text != 42 || box != 42 || a != 1 || b != 1 || c != 1) {
            printf("literal=%d err=%d text=%d box=%d reclaimed=%d/%d/%d\n", l, code, text, box, a, b, c);
            ++failures;
            break;
        }
    }
    if (rebuild_many(4096) != 4096 || kzig_last_error()) return 3;
    if (clean() != 2048) return 4;
    return failures;
}
