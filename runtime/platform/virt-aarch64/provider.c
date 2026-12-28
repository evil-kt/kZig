// Minimal host-supplied services. No libc, dynamic loader, OS or semihosting.
#include <stdint.h>

static uint8_t storage[256];
static uint32_t used;
static int32_t failure;
static volatile uint32_t *const uart = (volatile uint32_t *)0x09000000;

int32_t kz_alloc(int32_t length) {
    if (length < 0 || (uint32_t)length > sizeof storage - used) return -1;
    uint32_t first = used;
    used += (uint32_t)length;
    return (int32_t)first;
}

void kz_failure(int32_t code) {
    failure = code;
}

void kz_write(int32_t offset, int32_t value) {
    if ((uint32_t)offset >= used) {
        kz_failure(3);
        return;
    }
    storage[offset] = (uint8_t)value;
}

int32_t kz_read(int32_t offset) {
    if ((uint32_t)offset >= used) {
        kz_failure(4);
        return -1;
    }
    return storage[offset];
}

void platform_report(int32_t code) {
    const char *text = code == 0 && failure == 0 ? "KZIG_BARE_OK 42\r\n" : "KZIG_BARE_ERROR\r\n";
    while (*text) *uart = (uint8_t)*text++;
}
