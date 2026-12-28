#include "variance.h"

int main(void) {
    if (widen(1) != 42 || kzig_last_error()) return 1;
    if (widen(128) != 42 || kzig_last_error()) return 2;
    return 0;
}
