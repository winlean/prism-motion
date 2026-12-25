#pragma once

#include <stdbool.h>
#include <pthread.h>

// Queue synchronization is scoped to submit/present/idle calls, never nested.
static inline bool ktx_queue_init(pthread_mutex_t *mutex) {
    return pthread_mutex_init(mutex, NULL) == 0;
}

static inline void ktx_queue_lock(pthread_mutex_t *mutex) {
    if (mutex) pthread_mutex_lock(mutex);
}

static inline void ktx_queue_unlock(pthread_mutex_t *mutex) {
    if (mutex) pthread_mutex_unlock(mutex);
}
