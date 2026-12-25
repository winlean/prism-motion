// Host: cc -std=c17 -D_POSIX_C_SOURCE=200809L -Wall -Wextra -pedantic
//       -pthread ktx_output_binding_test.c -o output_binding_test && ./output_binding_test
#include "../../main/cpp/ktx_output_binding.h"
#include "../../main/cpp/ktx_queue_guard.h"

#include <assert.h>
#include <errno.h>
#include <stdio.h>

static void test_output_binding(void) {
    ktx_output_binding binding = {0};
    int firstWindow = 0;
    int replacementWindow = 0;
    assert(!ktx_output_binding_can_reuse(&binding, &firstWindow, 170, 170, true));
    assert(!ktx_output_binding_can_reuse(&binding, NULL, 0, 0, true));

    // A successful native binding is idempotent only for the retained identity
    // and the exact requested size, with real surface/swapchain resources alive.
    ktx_output_binding_record_success(&binding, &firstWindow, 170, 170);
    assert(ktx_output_binding_can_reuse(&binding, &firstWindow, 170, 170, true));
    assert(!ktx_output_binding_can_reuse(&binding, &firstWindow, 170, 170, false));
    assert(!ktx_output_binding_can_reuse(&binding, &firstWindow, 171, 170, true));
    assert(!ktx_output_binding_can_reuse(&binding, &firstWindow, 170, 171, true));
    assert(!ktx_output_binding_can_reuse(&binding, NULL, 170, 170, true));
    // Reusing a Java wrapper cannot reuse the still-retained native identity.
    assert(!ktx_output_binding_can_reuse(&binding, &replacementWindow, 170, 170, true));

    // Store requested dimensions rather than a driver-clamped swapchain extent.
    ktx_output_binding_record_success(&binding, &firstWindow, 1, 1);
    assert(ktx_output_binding_can_reuse(&binding, &firstWindow, 1, 1, true));
    assert(!ktx_output_binding_can_reuse(&binding, &firstWindow, 64, 64, true));

    // Clear, swapchain destruction, or a WSI error invalidates success even when
    // the native resource handles have not yet been cleared.
    ktx_output_binding_invalidate(&binding);
    assert(!ktx_output_binding_can_reuse(&binding, &firstWindow, 1, 1, true));
    ktx_output_binding_record_success(&binding, &firstWindow, 170, 170);
    ktx_output_binding_invalidate(&binding);
    assert(!ktx_output_binding_can_reuse(&binding, &firstWindow, 170, 170, true));
    assert(!ktx_output_binding_can_reuse(&binding, &replacementWindow, 170, 170, true));

    ktx_output_binding_record_success(&binding, &replacementWindow, 170, 170);
    assert(ktx_output_binding_can_reuse(&binding, &replacementWindow, 170, 170, true));
    assert(!ktx_output_binding_can_reuse(&binding, &firstWindow, 170, 170, true));
    ktx_output_binding_invalidate(&binding);
    ktx_output_binding_invalidate(&binding);
    assert(!ktx_output_binding_can_reuse(&binding, &replacementWindow, 170, 170, true));
    puts("output binding: identity, requested size, readiness and invalidation passed");
}

typedef struct {
    pthread_mutex_t *mutex;
    bool acquired;
} queue_probe;

static void *probe_queue(void *arg) {
    queue_probe *probe = arg;
    const int result = pthread_mutex_trylock(probe->mutex);
    assert(result == 0 || result == EBUSY);
    probe->acquired = result == 0;
    if (probe->acquired) ktx_queue_unlock(probe->mutex);
    return NULL;
}

static bool try_queue_from_other_thread(pthread_mutex_t *mutex) {
    queue_probe probe = {.mutex = mutex};
    pthread_t thread;
    assert(pthread_create(&thread, NULL, probe_queue, &probe) == 0);
    assert(pthread_join(thread, NULL) == 0);
    return probe.acquired;
}

static void test_queue_guard(void) {
    pthread_mutex_t mutex;
    assert(ktx_queue_init(&mutex));
    ktx_queue_lock(NULL);
    ktx_queue_unlock(NULL);
    assert(try_queue_from_other_thread(&mutex));
    for (int attempt = 0; attempt < 2; attempt++) {
        ktx_queue_lock(&mutex);
        assert(!try_queue_from_other_thread(&mutex));
        ktx_queue_unlock(&mutex);
        assert(try_queue_from_other_thread(&mutex));
    }
    assert(pthread_mutex_destroy(&mutex) == 0);
    puts("queue guard: exclusive ownership, contention and balanced unlock passed");
}

int main(void) {
    test_output_binding();
    test_queue_guard();
}
