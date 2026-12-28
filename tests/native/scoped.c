#include "scoped.h"
static unsigned events;

void kzig_trace(uint32_t event) { events = events * 10 + event; }

int main(void) {
    if (scoped(40) != 42 || kzig_last_error() || events != 56) return 1;
    events = 0;
    if (scoped(0) != 42 || kzig_last_error() || events != 56) return 2;
    events = 0;
    if (scoped(-1) != 0 || kzig_last_error() != 4 || events != 56) return 3;
    events = 0;
    if (nested_inline(40) != 42 || kzig_last_error() || events != 1342) return 4;
    return 0;
}
