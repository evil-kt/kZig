#include "monitors.h"
#include <stdatomic.h>
#include <pthread.h>
#include <sched.h>

enum { COUNT = 500, WORKERS = 4 };
static int64_t token;
static _Atomic int entered;
static _Atomic int contended;
static _Atomic int release_owner;
static _Atomic int failed;

void kzig_monitor_event(uint32_t event) {
    if (event == 1) ++contended;
}

int32_t wait_in_c(int64_t key) {
    /* Same identity, same thread, nested C entry. */
    int result = add_locked(key, 1);
    entered = 1;
    while (!release_owner) sched_yield();
    return result;
}

static void *owner(void *arg) {
    (void)arg;
    if (hold(token) != 2 || kzig_last_error()) ++failed;
    return NULL;
}

static void *worker(void *arg) {
    (void)arg;
    if (add_locked(token, COUNT) <= 2 || kzig_last_error()) ++failed;
    return NULL;
}

int main(void) {
    if (manual_monitor() != 42 || kzig_last_error()) return 1;
    token = monitor_create();
    if (!token || kzig_last_error()) return 2;
    if (throw_locked(token) != 0 || kzig_last_error() != 4) return 3;
    if (return_locked(token) || kzig_last_error()) return 4;
    pthread_t holder, writers[WORKERS];
    if (pthread_create(&holder, NULL, owner, NULL)) return 5;
    while (!entered) sched_yield();
    for (int i = 0; i < WORKERS; ++i)
        if (pthread_create(&writers[i], NULL, worker, NULL)) return 6;
    while (contended < WORKERS) sched_yield();
    /* A waiting thread must park before it waits for the object monitor.
       The owner stays inside C until the shared collection is complete. */
    if (monitor_collect() || kzig_last_error()) return 7;
    release_owner = 1;
    for (int i = 0; i < 64; ++i) if (monitor_collect() || kzig_last_error()) return 8;
    for (int i = 0; i < WORKERS; ++i) if (pthread_join(writers[i], NULL)) return 9;
    if (pthread_join(holder, NULL) || failed) return 10;
    if (monitor_close(token) != COUNT * WORKERS + 2 || kzig_last_error()) return 11;
    if (monitor_collect() != 1 || kzig_last_error()) return 12;
    return 0;
}
