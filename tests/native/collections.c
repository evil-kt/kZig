#include "collections.h"

int main(void) {
    if (arrays(1) != 9) return 1;
    if (arrays(34) != 42) return 2;
    if (arrays(4096) != 4104) return 3;
    return 0;
}
