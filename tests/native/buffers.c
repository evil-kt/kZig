#include "buffers.h"
#include <stddef.h>

_Static_assert(sizeof(K_buffers_Entry) == 12, "stride");
_Static_assert(offsetof(K_buffers_Entry, n) == 4, "layout");

int32_t read_value(int32_t value) { return value; }

int32_t adjust(K_buffers_Entry *entries, int32_t count, const int32_t *delta, int32_t size, int32_t offset) {
    if (count != size) return -1;
    if (count == 0) return entries == NULL && delta == NULL ? 0 : -2;
    if (during_borrow() != 42 || kzig_last_error()) return -3;
    for (int32_t i = 0; i < count; ++i) {
        if (entries[i].tag != 1 || entries[i].flags != 4) return -4;
        entries[i].n += delta[i] + offset;
    }
    return count;
}

int32_t sum_values(const int32_t *nums, int32_t count) {
    int32_t sum = 0;
    for (int32_t i = 0; i < count; ++i) sum += nums[i];
    return sum;
}

int main(void) {
    for (int i = 0; i < 32; ++i) {
        if (borrow_arrays(40) != 42 || kzig_last_error()) return 1;
        if (copy_list() != 42 || kzig_last_error()) return 2;
        if (sum_in_arena(40) != 42 || kzig_last_error()) return 3;
    }
    return 0;
}
