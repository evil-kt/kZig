#include "weak.h"

int main(void) {
    for (int i = 0; i < 128; ++i) {
        int64_t key = make_weak(42);
        if (!key || kzig_last_error()) return 1;
        if (weak_wrong(key) != 0 || kzig_last_error() != 5) return 2;
        if (weak_value(key) != 42 || kzig_last_error()) return 3;
        if (weak_collect() != 1 || kzig_last_error()) return 4;
        if (weak_value(key) != -1 || kzig_last_error()) return 5;
        int64_t next = make_weak(40);
        if (next == key || forget_weak(key) || weak_value(key) != -1) return 6;
        if (!forget_weak(next) || forget_weak(next)) return 7;
        if (weak_value(next) != -1 || weak_collect() != 1) return 8;
    }
    return 0;
}
