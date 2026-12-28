#include "blocking.h"
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <unistd.h>

static pthread_t worker;
static int channel[2];
static _Atomic int waiting;
static _Atomic int result;

/* The input system call is reachable only after the reader has parked. */
void kzig_input_event(void) { waiting = 1; }

static void *collect(void *unused) {
    (void)unused;
    while (!waiting) sched_yield();
    if (collect_during_input() != 0 || kzig_last_error()) result = 1;
    const char line[] = "KZIG_INPUT_OK 42\r\n";
    if (write(channel[1], line, sizeof(line) - 1) != sizeof(line) - 1) result = 2;
    close(channel[1]);
    return NULL;
}

int32_t prepare_input(void) {
    if (pipe(channel) || dup2(channel[0], STDIN_FILENO) < 0) return 1;
    if (channel[0] != STDIN_FILENO) close(channel[0]);
    return pthread_create(&worker, NULL, collect, NULL);
}

int32_t input_done(void) {
    if (pthread_join(worker, NULL)) return 3;
    return result;
}
