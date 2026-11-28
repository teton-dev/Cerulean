// The rule for which Vulkan devices can run the renderer (vkcheck.h), and opening a custom driver package. Plain C on
// Vulkan alone: also built into the picker's probe program (android/native/vkprobe.c).
#include "vkcheck.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#ifdef __ANDROID__
#include <dirent.h>
#include <dlfcn.h>
#include <sys/system_properties.h>
#endif
#ifdef LGPE_VOLK
#include <adrenotools/driver.h>
#endif

#ifdef LGPE_VOLK
const char *const vkcheck_ext[] = {VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME, VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME,
                                   VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME, VK_EXT_EXTENDED_DYNAMIC_STATE_2_EXTENSION_NAME};
const size_t vkcheck_n_ext = sizeof vkcheck_ext / sizeof *vkcheck_ext;
// (core in 1.2; the last two are what VK_KHR_dynamic_rendering needs on a 1.1 driver)
const char *const vkcheck_ext_11[] = {VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME, VK_KHR_DEPTH_STENCIL_RESOLVE_EXTENSION_NAME,
                                      VK_KHR_CREATE_RENDERPASS_2_EXTENSION_NAME};
const size_t vkcheck_n_ext_11 = sizeof vkcheck_ext_11 / sizeof *vkcheck_ext_11;

static bool has_ext(const VkExtensionProperties *e, uint32_t n, const char *name) {
    for (uint32_t i = 0; i < n; i++) if (!strcmp(e[i].extensionName, name)) return true;
    return false;
}
#endif

void vkcheck_switch(uint32_t *cap, bool *force_old) {
    *cap = VK_API_VERSION_1_3, *force_old = false;
#ifdef __ANDROID__
    char v[PROP_VALUE_MAX] = "";
    __system_property_get("debug.lgpe.vkapi", v);
    if (!strcmp(v, "11")) *cap = VK_API_VERSION_1_1;
    if (!strcmp(v, "12")) *cap = VK_API_VERSION_1_2;
    *force_old = !strcmp(v, "old");
#endif
}

void vkcheck_device(VkPhysicalDevice pd, const VkPhysicalDeviceProperties *p, uint32_t inst_api, uint32_t cap,
                    bool force_old, VkCheck *out) {
    uint32_t api = p->apiVersion < inst_api ? p->apiVersion : inst_api;
    if (api > cap) api = cap;
    out->api = VK_MAKE_API_VERSION(0, VK_API_VERSION_MAJOR(api), VK_API_VERSION_MINOR(api), 0);
    out->usable = out->api >= VK_API_VERSION_1_3 && !force_old;
    out->missing[0] = 0;
    if (force_old) { snprintf(out->missing, sizeof out->missing, "(debug.lgpe.vkapi old)"); return; }
    if (out->usable) return;
#ifdef LGPE_VOLK
    if (out->api < VK_API_VERSION_1_1) { snprintf(out->missing, sizeof out->missing, "Vulkan 1.1"); return; }
    uint32_t ne = 0;
    vkEnumerateDeviceExtensionProperties(pd, NULL, &ne, NULL);
    VkExtensionProperties *ep = calloc(ne ? ne : 1, sizeof *ep);
    if (ep) vkEnumerateDeviceExtensionProperties(pd, NULL, &ne, ep);
    else ne = 0;
    size_t len = 0;
    int k = 0;
    for (size_t i = 0; i < vkcheck_n_ext + vkcheck_n_ext_11; i++) {
        const char *e = i < vkcheck_n_ext ? vkcheck_ext[i] : vkcheck_ext_11[i - vkcheck_n_ext];
        if ((i >= vkcheck_n_ext && out->api >= VK_API_VERSION_1_2) || has_ext(ep, ne, e)) continue;
        k++;
        if (len < sizeof out->missing)
            len += (size_t)snprintf(out->missing + len, sizeof out->missing - len, "%s%s", len ? ", " : "", e);
    }
    free(ep);
    out->usable = k == 0;
#else
    (void)pd;
    snprintf(out->missing, sizeof out->missing, "Vulkan 1.3");
#endif
}

#ifdef LGPE_VOLK
bool vkcheck_driver_library(const char *dir, char *out, size_t cap) {
    char p[1200];
    snprintf(p, sizeof p, "%s/meta.json", dir);
    FILE *f = fopen(p, "r");
    if (f) {
        char js[8192];
        size_t n = fread(js, 1, sizeof js - 1, f);
        fclose(f);
        js[n] = 0;
        const char *k = strstr(js, "\"libraryName\"");
        const char *c = k ? strchr(k + 13, ':') : NULL;
        const char *q = c ? strchr(c, '"') : NULL;
        const char *e = q ? strchr(q + 1, '"') : NULL;
        if (e && e > q + 1 && (size_t)(e - q - 1) < cap && !memchr(q + 1, '/', (size_t)(e - q - 1))) {
            memcpy(out, q + 1, (size_t)(e - q - 1));
            out[e - q - 1] = 0;
            return true;
        }
    }
    DIR *d = opendir(dir);
    struct dirent *e;
    while (d && (e = readdir(d))) {
        size_t l = strlen(e->d_name);
        if (l > 3 && !strcmp(e->d_name + l - 3, ".so") && l < cap) {
            memcpy(out, e->d_name, l + 1);
            closedir(d);
            return true;
        }
    }
    if (d) closedir(d);
    return false;
}

PFN_vkGetInstanceProcAddr vkcheck_open_custom(const char *dir, const char *hooks, char *lib, size_t lib_cap) {
    if (!vkcheck_driver_library(dir, lib, lib_cap)) return NULL;
    void *h = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM, NULL, hooks, dir, lib, NULL, NULL);
    return h ? (PFN_vkGetInstanceProcAddr)dlsym(h, "vkGetInstanceProcAddr") : NULL;
}
#endif
