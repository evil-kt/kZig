#include "pointers.h"
#include <stdint.h>
#include <stddef.h>

static K_pointers_Cell *expected;
int32_t c_update(K_pointers_Cell *cell) {
    if (cell != expected) return -2;
    cell->x += 1;
    return cell->x;
}

int32_t c_peek(const K_pointers_Cell *cell) { return cell->x; }

int main(void) {
    K_pointers_Cell cell = {.x = 38, .y = 2};
    expected = &cell;
    if (round_pointer(&cell) != 42 || cell.x != 40 || kzig_last_error()) return 1;
    if (observe_pointer(&cell) != 42 || kzig_last_error()) return 9;
    write_int(&cell.y, 42);
    if (cell.y != 42 || kzig_last_error()) return 2;
    if (nullable(NULL) != -1 || kzig_last_error()) return 3;
    if (nullable(&cell) != 40 || kzig_last_error()) return 4;
    if (round_pointer(NULL) != 0 || kzig_last_error() != 4) return 5;
    _Alignas(8) int8_t bytes[3] = {4, 41, 5};
    if (byte_at(&bytes[1]) != 42 || bytes[1] != 42 || bytes[0] != 4 || bytes[2] != 5) return 6;
    if (validate_address((int64_t)(intptr_t)&bytes[1]) != 0 || kzig_last_error() != 4) return 7;
    write_int(NULL, 99);
    if (kzig_last_error() != 4) return 8;
    return 0;
}
