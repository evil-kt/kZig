#include "defaults.h"
static int order;
int32_t step(int32_t n) { order = order * 10 + n; return n; }
int main(void) {
    if (defaults() != 28 || order != 341) return 1;
    order = 0;
    if (named() != 42 || order != 933) return 2;
    return 0;
}
