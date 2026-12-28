#include "lexical.h"
int main(void) {
    if (branch(1) != 42 || branch(0) != 3) return 1;
    if (loopvar(42) != 42 || loopvar(0) != 0) return 2;
    if (after(-41) != 42 || after(41) != 42) return 3;
    if (interior_return() != 42 || kzig_last_error()) return 4;
    return 0;
}
