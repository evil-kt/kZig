#include "symbols.h"

int main(void) {
    if (a(41) != 42 || b(40) != 42 || result(40) != 42 || count(40) != 42) return 1;
    if (sum(40, 2) != 42) return 2;
    return 0;
}
