#include "scopetargets.h"
int main(void) {
    for (int i = 0; i < 10; ++i) {
        if (scope_targets(40) != 42 || kzig_last_error()) return 1;
        if (collect_targets() != 3 || kzig_last_error()) return 2;
    }
    return 0;
}
