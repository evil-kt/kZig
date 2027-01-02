#include "boundary.h"
#include <assert.h>

int main(void) {
    assert(isolated_chain(42) == 42 && kzig_last_error() == 0);
    assert(assert_checked(-3) == -1 && kzig_last_error() == 0);
    assert(assert_uncaught(0) == 0 && kzig_last_error() == 19);
    assert(assert_uncaught(55) == 55 && kzig_last_error() == 0);
    return 0;
}
