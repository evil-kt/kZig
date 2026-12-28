#include "records.h"
#include <stddef.h>

_Static_assert(sizeof(K_records_A) == 12, "A size");
_Static_assert(_Alignof(K_records_A) == 4, "A alignment");
_Static_assert(offsetof(K_records_A, kind) == 0, "kind");
_Static_assert(offsetof(K_records_A, id) == 4, "id");
_Static_assert(offsetof(K_records_A, flags) == 8, "flags");
_Static_assert(sizeof(K_records_B) == 16, "B size");
_Static_assert(offsetof(K_records_B, tail) == 12, "tail");

static int32_t sequence = 0;
int32_t tick(int32_t n) {
    sequence = sequence * 10 + n;
    return n;
}

K_records_B c_record(K_records_B b) {
    b.a.id += 1;
    return b;
}

int main(void) {
    K_records_A a[2] = {{.kind = -1, .id = 40, .flags = 7}, {0}};
    if ((char *)&a[1] - (char *)&a[0] != 12) return 1;
    K_records_B result = round_trip((K_records_B){.a = a[0], .tail = 12});
    if (result.a.kind != -1 || result.a.id != 42 || result.a.flags != 7 || result.tail != 12) return 2;
    if (object_model() != 42) return 3;
    if (field_order() != 123 || sequence != 123) return 4;
    return 0;
}
