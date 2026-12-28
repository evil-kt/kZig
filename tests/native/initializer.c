#include "initializer.h"
static int sequence;
int32_t tick(int32_t value) { sequence = sequence * 10 + value; return value; }
int main(void) {
    if (init(1) != 42 || kzig_last_error()) return 1;
    if (sequence != 1233) return 2;
    return 0;
}
