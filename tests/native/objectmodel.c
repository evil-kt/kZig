#include "objectmodel.h"
#include <stdio.h>

static int limit(int32_t (*run)(int32_t)) {
    for (int n = 0; n <= 125; n++) {
        int result = run(n);
        if (n <= 121 ? result != 2 * n || kzig_last_error() != 0 : kzig_last_error() != 10)
            return 0;
    }
    return run(21) == 42 && kzig_last_error() == 0;
}

int main(void) {
    if (!limit(concrete_limit) || !limit(erased_limit)) return 1;
    for (int n = 1; n <= 32; n++) {
        int result = exercise_objects(n);
        if (result != 42 || kzig_last_error()) {
            fprintf(stderr, "object dispatch n=%d result=%d error=%u\n", n, result, kzig_last_error());
            return 2;
        }
        if (object_snapshot(n) != n || kzig_last_error()) return 3;
        if (manual_object(n) != n || kzig_last_error()) return 4;
        if (shared_object(n) != -n || kzig_last_error()) return 5;
        if (collect_objects() != 1 || kzig_last_error()) return 6;
    }
    return 0;
}
