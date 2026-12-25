#include "ktx_engine_registry.h"

#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>

#define REGISTRY_BUCKETS 64

struct ktx_engine_ref {
    int64_t handle;
    ktx_engine *engine;
    atomic_uint refs;
    ktx_engine_ref *next;
};

static pthread_mutex_t registry_mutex = PTHREAD_MUTEX_INITIALIZER;
static ktx_engine_ref *registry[REGISTRY_BUCKETS];
static ktx_engine_ref *deferred;
static uint64_t next_handle = 1;

static size_t bucket_index(int64_t handle) {
    return (uint64_t)handle % REGISTRY_BUCKETS;
}

static void destroy_or_defer(ktx_engine_ref *ref) {
    if (ktx_engine_destroy(ref->engine)) {
        free(ref);
        return;
    }
    // The handle is retired, but the native owner must survive until GPU work retires.
    pthread_mutex_lock(&registry_mutex);
    ref->next = deferred;
    deferred = ref;
    pthread_mutex_unlock(&registry_mutex);
}

void ktx_engine_registry_retry_deferred(void) {
    pthread_mutex_lock(&registry_mutex);
    ktx_engine_ref *pending = deferred;
    deferred = NULL;
    pthread_mutex_unlock(&registry_mutex);

    while (pending) {
        ktx_engine_ref *next = pending->next;
        destroy_or_defer(pending);
        pending = next;
    }
}

int64_t ktx_engine_registry_create(void) {
    ktx_engine_registry_retry_deferred();
    // Reserve the owner record before native creation so cleanup never allocates.
    ktx_engine_ref *ref = malloc(sizeof(*ref));
    if (!ref) return 0;
    ref->engine = ktx_engine_create();
    if (!ref->engine) {
        free(ref);
        return 0;
    }
    atomic_init(&ref->refs, 1);

    pthread_mutex_lock(&registry_mutex);
    // Never reuse a handle, including after counter exhaustion.
    if (next_handle > INT64_MAX) {
        pthread_mutex_unlock(&registry_mutex);
        ktx_engine_ref_release(ref);
        return 0;
    }
    int64_t handle = (int64_t)next_handle++;
    ref->handle = handle;
    size_t bucket = bucket_index(handle);
    ref->next = registry[bucket];
    registry[bucket] = ref;
    pthread_mutex_unlock(&registry_mutex);
    return handle;
}

ktx_engine *ktx_engine_registry_acquire(int64_t handle, ktx_engine_ref **ref) {
    *ref = NULL;
    if (handle <= 0) return NULL;
    pthread_mutex_lock(&registry_mutex);
    ktx_engine_ref *entry = registry[bucket_index(handle)];
    while (entry && entry->handle != handle) entry = entry->next;
    if (entry && atomic_load_explicit(&entry->refs, memory_order_relaxed) != UINT_MAX) {
        atomic_fetch_add_explicit(&entry->refs, 1, memory_order_relaxed);
        *ref = entry;
    }
    pthread_mutex_unlock(&registry_mutex);
    return *ref ? (*ref)->engine : NULL;
}

void ktx_engine_registry_remove(int64_t handle) {
    if (handle <= 0) return;
    ktx_engine_registry_retry_deferred();
    pthread_mutex_lock(&registry_mutex);
    ktx_engine_ref **link = &registry[bucket_index(handle)];
    while (*link && (*link)->handle != handle) link = &(*link)->next;
    ktx_engine_ref *entry = *link;
    if (entry) *link = entry->next;
    pthread_mutex_unlock(&registry_mutex);
    ktx_engine_ref_release(entry);
}

void ktx_engine_ref_release(ktx_engine_ref *ref) {
    if (ref && atomic_fetch_sub_explicit(&ref->refs, 1, memory_order_acq_rel) == 1) {
        destroy_or_defer(ref);
    }
}
