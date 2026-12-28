#include "atomics.h"
#include <pthread.h>
#include <stdatomic.h>
#include <sched.h>

enum { WORKERS = 4, COUNT = 500 };
static int64_t token;
static _Atomic int ready;
static _Atomic int start;
static _Atomic int winners;
static _Atomic int failed;

static void *work(void *unused) {
    (void)unused;
    ++ready;
    while (!start) sched_yield();
    const int won = atomic_work(token, COUNT);
    if (kzig_last_error() || won < 0 || won > 1) ++failed;
    winners += won;
    return NULL;
}

int main(void) {
    if (atomic_ops(40) != 42 || kzig_last_error()) return 1;
    token = atomic_create();
    if (!token || kzig_last_error()) return 2;
    pthread_t workers[WORKERS];
    for (int i = 0; i < WORKERS; ++i)
        if (pthread_create(&workers[i], NULL, work, NULL)) return 3;
    while (ready != WORKERS) sched_yield();
    start = 1;
    for (int i = 0; i < 96; ++i) if (atomic_collect() || kzig_last_error()) return 4;
    for (int i = 0; i < WORKERS; ++i) if (pthread_join(workers[i], NULL)) return 5;
    if (failed || winners != 1) return 6;
    if (atomic_result(token, WORKERS * COUNT) != 42 || kzig_last_error()) return 7;
    if (atomic_collect() != 4 || kzig_last_error()) return 8;
    return 0;
}
