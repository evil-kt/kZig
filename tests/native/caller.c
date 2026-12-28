#include "sample.h"
#include "sample.h"
#include <stdint.h>

int main(void) {
    if (kt_add(20, 22) != 42) return 1;
    if (kt_add(INT32_MAX, 1) != INT32_MIN) return 2;
    if (kt_call_c(21) != 42) return 3;
    return 0;
}
