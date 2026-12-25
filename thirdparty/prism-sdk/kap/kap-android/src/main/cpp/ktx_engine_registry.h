#pragma once

#include "ktx_vk_engine.h"

#include <stdint.h>

typedef struct ktx_engine_ref ktx_engine_ref;

int64_t ktx_engine_registry_create(void);
ktx_engine *ktx_engine_registry_acquire(int64_t handle, ktx_engine_ref **ref);
void ktx_engine_registry_remove(int64_t handle);
void ktx_engine_registry_retry_deferred(void);
void ktx_engine_ref_release(ktx_engine_ref *ref);
