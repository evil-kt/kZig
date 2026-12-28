#include "compute.h"
#ifdef KZIG_SUPPLIED
extern uint32_t backing_calls(void);
#endif

int main(void) {
    if (compute(40) != 42) return 1;
    if (compute(-2) != 0) return 2;
#ifdef KZIG_SUPPLIED
    if (!backing_calls()) return 3;
    if (kzig_last_error()) return 4;
#endif
    return 0;
}
