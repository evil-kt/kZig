#include "trace.h"
#include <assert.h>
#ifdef NDEBUG
#error "native checks require assertions"
#endif
#include <string.h>
#include <pthread.h>

static void *other(void *unused) {
    (void)unused;
    assert(!kzig_last_trace_size());
    assert(trace_strict(0) == 0 && kzig_last_error() == 6);
    assert(kzig_last_trace_size() == 1 && !kzig_last_trace_truncated());
    assert(!strcmp(kzig_trace_function(0), "trace.trace_strict"));
    return NULL;
}

int main(void) {
    assert(trace_check(9) == 0 && kzig_last_error() == 5);
    assert(kzig_last_trace_size() == 3 && !kzig_last_trace_truncated());
    assert(!strcmp(kzig_trace_function(0), "trace.leaf"));
    assert(!strcmp(kzig_trace_function(1), "trace.middle"));
    assert(!strcmp(kzig_trace_function(2), "trace.trace_check"));
    assert(!strcmp(kzig_trace_file(0), "Trace.kt"));
    assert(kzig_trace_line(0) == 5 && kzig_trace_column(0) > 0);
    assert(kzig_trace_line(1) == 11 && kzig_trace_line(2) == 22);
    assert(!kzig_trace_function(3) && !kzig_trace_file(UINT32_MAX) && !kzig_trace_line(3));
    pthread_t thread;
    assert(!pthread_create(&thread, NULL, other, NULL));
    assert(!pthread_join(thread, NULL));
    assert(kzig_last_error() == 5 && kzig_last_trace_size() == 3);
    assert(trace_depth(24) == 0 && kzig_last_trace_size() == 16 && kzig_last_trace_truncated());
    assert(trace_check(0) == 42 && !kzig_last_error() && !kzig_last_trace_size());
    return 0;
}
