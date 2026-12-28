#include "refs.h"

static int count = 0;
int32_t tick(int32_t x) {
    count += x;
    return count;
}

int main(void) {
    if (references() != 42) return 1;
    if (count != 1) return 2;
    return 0;
}
