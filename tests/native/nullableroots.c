#include "nullableroots.h"
#include <assert.h>
#ifdef NDEBUG
#error "native checks require assertions"
#endif

int main(void) {
    for (int i = 0; i < 32; ++i) {
        assert(nullable_gc() == 42 && kzig_last_error() == 0);
        assert(nullable_shared() == 42 && kzig_last_error() == 0);
    }
    assert(parse_error(2) == 0 && kzig_last_error() == 15);
    assert(parse_error(0) == 0 && kzig_last_error() == 4);
    return 0;
}
