// Whether a Vulkan device can run the renderer, and at which version: the one rule the game (device.c pick_device /
// create_device) and the check before setup (android/native/vkprobe.c, run by the game picker) both apply.
//
// 1.3, or (Android: every call through volk) 1.1 / 1.2 with the extensions that stand in for 1.3's dynamic rendering,
// synchronization2 and extended dynamic state (and on 1.1, timeline semaphores). Desktop builds need 1.3.
// Test switch (Android) debug.lgpe.vkapi: 11 / 12 drive a 1.3 driver as a 1.1 / 1.2 one; "old" makes every driver
// count as too old.
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#ifdef LGPE_VOLK
#include "volk.h"
#else
#include <vulkan/vulkan.h>
#endif

#ifdef LGPE_VOLK
extern const char *const vkcheck_ext[];     // below 1.3
extern const size_t vkcheck_n_ext;
extern const char *const vkcheck_ext_11[];  // below 1.2 as well
extern const size_t vkcheck_n_ext_11;
#endif

// The highest version to drive a device at, and whether every driver counts as too old (debug.lgpe.vkapi).
void vkcheck_switch(uint32_t *cap, bool *force_old);

typedef struct {
    uint32_t api;        // major.minor the device would be driven at (the device's, the instance's and the cap's lowest)
    bool usable;
    char missing[400];   // what it lacks (the extensions' names), "" when usable
} VkCheck;
void vkcheck_device(VkPhysicalDevice pd, const VkPhysicalDeviceProperties *p, uint32_t inst_api, uint32_t cap,
                    bool force_old, VkCheck *out);

#ifdef LGPE_VOLK
// A custom driver package's folder (meta.json "libraryName", else its first .so): its library's file name.
bool vkcheck_driver_library(const char *dir, char *out, size_t cap);
// The custom driver in dir (ending in '/') through libadrenotools, whose hook libraries are in hooks (ending in '/');
// its library's file name into lib. NULL when it can't be opened.
PFN_vkGetInstanceProcAddr vkcheck_open_custom(const char *dir, const char *hooks, char *lib, size_t lib_cap);
#endif
