// Host: cc -std=c17 -Wall -Wextra -pthread ktx_engine_registry_test.c ../../main/cpp/ktx_engine_registry.c -o registry_test
#define _POSIX_C_SOURCE 200809L
#include "../../main/cpp/ktx_engine_registry.h"

#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>

#define ENGINE_MAGIC 0x1234abdcU
#define THREAD_COUNT 4
#define ENTRY_COUNT 130

struct ktx_engine {
    unsigned magic;
    unsigned destroy_failures;
};

static atomic_uint destroyed;
static atomic_uint destroy_attempts;
static bool fail_create;

ktx_engine *ktx_engine_create(void) {
    if (fail_create) return NULL;
    ktx_engine *engine = calloc(1, sizeof(*engine));
    assert(engine);
    engine->magic = ENGINE_MAGIC;
    return engine;
}

bool ktx_engine_destroy(ktx_engine *engine) {
    assert(engine->magic == ENGINE_MAGIC);
    atomic_fetch_add(&destroy_attempts, 1);
    if (engine->destroy_failures != 0) {
        engine->destroy_failures--;
        return false;
    }
    engine->magic = 0;
    atomic_fetch_add(&destroyed, 1);
    free(engine);
    return true;
}

static void expect_missing(int64_t handle) {
    ktx_engine_ref *ref;
    assert(!ktx_engine_registry_acquire(handle, &ref));
    assert(!ref);
    ktx_engine_registry_remove(handle);
    ktx_engine_ref_release(ref);
}

static void test_handles(void) {
    fail_create = true;
    assert(ktx_engine_registry_create() == 0);
    fail_create = false;
    expect_missing(0);
    expect_missing(-1);
    expect_missing(INT64_MAX);

    int64_t handles[ENTRY_COUNT];
    for (size_t i = 0; i < ENTRY_COUNT; ++i) {
        handles[i] = ktx_engine_registry_create();
        assert(handles[i] > 0);
        if (i) assert(handles[i] > handles[i - 1]);
    }
    unsigned before = atomic_load(&destroyed);
    for (size_t i = 0; i < ENTRY_COUNT; i += 2) {
        ktx_engine_ref *first, *second;
        ktx_engine *engine = ktx_engine_registry_acquire(handles[i], &first);
        assert(engine && engine->magic == ENGINE_MAGIC);
        assert(ktx_engine_registry_acquire(handles[i], &second) == engine);
        ktx_engine_registry_remove(handles[i]);
        expect_missing(handles[i]);
        assert(atomic_load(&destroyed) == before);
        ktx_engine_ref_release(first);
        assert(atomic_load(&destroyed) == before);
        ktx_engine_ref_release(second);
        assert(atomic_load(&destroyed) == ++before);
    }
    for (size_t i = 1; i < ENTRY_COUNT; i += 2) {
        ktx_engine_ref *ref;
        assert(ktx_engine_registry_acquire(handles[i], &ref));
        ktx_engine_ref_release(ref);
        ktx_engine_registry_remove(handles[i]);
        expect_missing(handles[i]);
        assert(atomic_load(&destroyed) == ++before);
    }
    int64_t next = ktx_engine_registry_create();
    assert(next > handles[ENTRY_COUNT - 1]);
    for (size_t i = 0; i < ENTRY_COUNT; ++i) expect_missing(handles[i]);
    ktx_engine_registry_remove(next);
    assert(atomic_load(&destroyed) == ++before);
}

struct race {
    int64_t handle;
    pthread_barrier_t acquired;
    pthread_barrier_t removed;
};

static void meet(pthread_barrier_t *barrier) {
    int status = pthread_barrier_wait(barrier);
    assert(status == 0 || status == PTHREAD_BARRIER_SERIAL_THREAD);
}

static void *in_flight_call(void *context) {
    struct race *race = context;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(race->handle, &ref);
    assert(engine && engine->magic == ENGINE_MAGIC);
    meet(&race->acquired);
    for (int i = 0; i < 100; ++i) {
        ktx_engine_ref *other;
        ktx_engine *current = ktx_engine_registry_acquire(race->handle, &other);
        if (!current) break;
        assert(current == engine && current->magic == ENGINE_MAGIC);
        ktx_engine_ref_release(other);
    }
    meet(&race->removed);
    assert(engine->magic == ENGINE_MAGIC);
    expect_missing(race->handle);
    ktx_engine_ref_release(ref);
    return NULL;
}

static void test_concurrent_close(void) {
    for (int round = 0; round < 100; ++round) {
        unsigned before = atomic_load(&destroyed);
        struct race race = {.handle = ktx_engine_registry_create()};
        assert(race.handle > 0);
        assert(pthread_barrier_init(&race.acquired, NULL, THREAD_COUNT + 1) == 0);
        assert(pthread_barrier_init(&race.removed, NULL, THREAD_COUNT + 1) == 0);
        pthread_t workers[THREAD_COUNT];
        for (int i = 0; i < THREAD_COUNT; ++i) {
            assert(pthread_create(&workers[i], NULL, in_flight_call, &race) == 0);
        }
        meet(&race.acquired);
        ktx_engine_registry_remove(race.handle);
        expect_missing(race.handle);
        assert(atomic_load(&destroyed) == before);
        meet(&race.removed);
        for (int i = 0; i < THREAD_COUNT; ++i) {
            assert(pthread_join(workers[i], NULL) == 0);
        }
        assert(atomic_load(&destroyed) == before + 1);
        assert(pthread_barrier_destroy(&race.acquired) == 0);
        assert(pthread_barrier_destroy(&race.removed) == 0);
    }
}

static void test_deferred_destroy(void) {
    unsigned before = atomic_load(&destroyed);
    unsigned attempts = atomic_load(&destroy_attempts);
    int64_t handle = ktx_engine_registry_create();
    assert(handle > 0);
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    assert(engine && engine->magic == ENGINE_MAGIC);
    engine->destroy_failures = 1;
    ktx_engine_registry_remove(handle);
    assert(atomic_load(&destroy_attempts) == attempts);
    ktx_engine_ref_release(ref);
    assert(atomic_load(&destroyed) == before);
    assert(atomic_load(&destroy_attempts) == attempts + 1);
    assert(!ktx_engine_registry_acquire(handle, &ref) && !ref);

    // A second close retries the retired owner without resurrecting its handle.
    ktx_engine_registry_remove(handle);
    assert(atomic_load(&destroyed) == before + 1);
    assert(atomic_load(&destroy_attempts) == attempts + 2);
    expect_missing(handle);
    assert(atomic_load(&destroy_attempts) == attempts + 2);

    int64_t another = ktx_engine_registry_create();
    assert(another > handle);
    engine = ktx_engine_registry_acquire(another, &ref);
    assert(engine && engine->magic == ENGINE_MAGIC);
    engine->destroy_failures = 2;
    ktx_engine_ref_release(ref);
    ktx_engine_registry_remove(another);
    assert(atomic_load(&destroyed) == before + 1);
    assert(atomic_load(&destroy_attempts) == attempts + 3);
    ktx_engine_registry_retry_deferred();
    assert(atomic_load(&destroyed) == before + 1);
    assert(atomic_load(&destroy_attempts) == attempts + 4);
    int64_t next = ktx_engine_registry_create();
    assert(next > another);
    assert(atomic_load(&destroyed) == before + 2);
    assert(atomic_load(&destroy_attempts) == attempts + 5);
    expect_missing(another);
    ktx_engine_registry_remove(next);
    assert(atomic_load(&destroyed) == before + 3);
    assert(atomic_load(&destroy_attempts) == attempts + 6);
}

int main(void) {
    test_handles();
    test_concurrent_close();
    test_deferred_destroy();
    assert(atomic_load(&destroyed) == ENTRY_COUNT + 104);
    puts("registry: colliding/stale handles, 100 concurrent close races, and deferred destruction retries passed");
    return 0;
}
