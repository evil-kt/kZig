#include "flow.h"
#include "modules.h"
#include <stdint.h>

static int32_t sequence = 0;
int32_t tick(int32_t n) {
    sequence = sequence * 10 + n;
    return n;
}

int main(void) {
    if (answer(6) != 42 || answer(0) != 0) return 1;
    if (ordered(1) != 111 || sequence != 123456) return 2;
    if (short_circuit(0) != 0 || sequence != 123456) return 3;
    if (short_circuit(7) != 1 || sequence != 1234567) return 4;
    if (control(6) != 11 || control(0) != 11) return 5;
    if (range_sum(INT32_MAX - 1, INT32_MAX) != -3) return 6;
    if (range_sum(3, 2) != 0 || range_sum(-3, 3) != 0) return 7;
    if (divide(INT32_MIN, -1) != INT32_MIN || divide(-8, 3) != -2) return 8;
    if (shift(-1, 33) != INT32_MAX || shift(-1, -1) != 1) return 9;
    return 0;
}
