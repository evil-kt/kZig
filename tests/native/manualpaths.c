#include "manualpaths.h"

int main(void) {
    for (int i = 0; i < 16; ++i) {
        if (branch_release(-4) != -1 || kzig_last_error()) return 1;
        if (branch_release(0) != 2 || kzig_last_error()) return 2;
        if (branch_release(40) != 42 || kzig_last_error()) return 3;
        if (replace_handle(40) != 42 || kzig_last_error()) return 4;
        if (loop_release(10) != 45 || kzig_last_error()) return 5;
    }
    return 0;
}
