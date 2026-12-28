#include "shared.h"
#include <stdio.h>
#include <pthread.h>
#include <stdatomic.h>
#include <sched.h>

static _Atomic unsigned phase;
static _Atomic unsigned failures;
static int64_t saved;

int32_t inside_isolation(void) {
    atomic_store(&phase, 1);
    for (int i = 0; i < 2000000; ++i) {
        if (atomic_load(&phase) == 2) return 2;
        sched_yield();
    }
    return -1;
}

int32_t native_callback(int64_t key, bool revoke) {
    if (inspect(key) != 42 || kzig_last_error()) return -2;
    if (revoke) return callback_retire(key);
    return by_ref(key);
}

static void *isolated(void *arg) {
    (void)arg;
    if (strict_window(saved) != 42 || kzig_last_error()) ++failures;
    return NULL;
}

static void *reader(void *arg) {
    (void)arg;
    for (int i = 0; i < 200; ++i) {
        if (inspect(saved) != 42 || by_ref(saved) != 42 || kzig_last_error()) ++failures;
        if (i % 10 == 0 && (reenter(saved, false) != 42 || kzig_last_error())) ++failures;
    }
    return NULL;
}

int main(void) {
    int64_t key = publish(40);
    if (!key || kzig_last_error()) return 1;
    if (shared_live() != 2 || shared_collect() != 0) return 2;
    if (inspect(key) != 42 || kzig_last_error()) return 3;
    if (wrong_type(key) != 0 || kzig_last_error() != 5) return 4;
    if (retire(key) != 42 || kzig_last_error()) return 5;
    if (inspect(key) != 0 || kzig_last_error() != 5) return 6;
    if (shared_collect() != 2 || shared_live() != 0) return 7;
    int64_t next = publish(40);
    if (next == key || inspect(next) != 42) return 8;
    if (inspect(key) != 0 || kzig_last_error() != 5) return 9;
    if (retire(next) != 42 || shared_collect() != 2) return 10;
    saved = publish(40);
    pthread_t worker;
    if (pthread_create(&worker, NULL, isolated, NULL)) return 11;
    for (int i = 0; i < 2000000 && !atomic_load(&phase); ++i) sched_yield();
    if (!atomic_load(&phase) || shared_collect() != 0) return 12;
    atomic_store(&phase, 2);
    if (pthread_join(worker, NULL) || atomic_load(&failures)) return 13;
    pthread_t group[3];
    for (int i = 0; i < 3; ++i) if (pthread_create(&group[i], NULL, reader, NULL)) return 14;
    for (int i = 0; i < 200; ++i) if (shared_collect() || kzig_last_error()) return 15;
    for (int i = 0; i < 3; ++i) if (pthread_join(group[i], NULL)) return 16;
    if (atomic_load(&failures)) return 17;
    if (rebuild(saved) != 42 || kzig_last_error()) return 18;
    for (int i = 0; i < 100; ++i) {
        int64_t callback_key = publish(40);
        if (reenter(callback_key, true) != 42 || kzig_last_error()) return 19;
        if (inspect(callback_key) != 0 || kzig_last_error() != 5) return 20;
        if (shared_collect() != 2 || shared_live() != 0) return 21;
    }
    return 0;
}
