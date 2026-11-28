// Whether a Vulkan driver can run the game, asked before the game is set up (android VulkanCheck.java, from the game
// picker). A program of its own, shipped as liblgpe-vkprobe.so beside the libraries (CMakeLists.txt: Android runs
// programs only from there), so a driver that crashes while it is asked takes only this process. The rule is the
// game's own (runtime/nvn/vulkan/vkcheck.c), test switch debug.lgpe.vkapi included.
//
//   liblgpe-vkprobe.so                    the system driver
//   liblgpe-vkprobe.so <driver folder>/   a custom driver package (libadrenotools; its hook libraries beside this program)
//
// Prints, for the device the game would pick (a usable one first, else the first):
//   gpu <name> / api <x.y.z> (the device's) / at <x.y> (the version it would be driven at) / usable <0|1> /
//   missing <what it lacks>
// and exits 0. When it can't tell (no driver, no instance, the custom library didn't load): "error <why>", exit 2.
#include <dlfcn.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "vkcheck.h"

static int fail(const char *why) {
    printf("error %s\n", why);
    return 2;
}

// The custom driver's library in this process (libadrenotools hands back its private loader even when the library
// can't be loaded, and that loader then runs the stock driver): as runtime/nvn/vulkan/gpu_driver.c gpu_driver_mapped.
static int mapped(const char *path) {
    FILE *f = fopen("/proc/self/maps", "r");
    char line[2048];
    int found = 0;
    while (f && !found && fgets(line, sizeof line, f)) found = strstr(line, path) != NULL;
    if (f) fclose(f);
    return found;
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IOLBF, 0);
    PFN_vkGetInstanceProcAddr gipa = NULL;
    char lib_path[1400] = "";
    if (argc > 1 && argv[1][0]) {
        char hooks[1100], lib[256];
        ssize_t n = readlink("/proc/self/exe", hooks, sizeof hooks - 1);  // (the extracted nativeLibraryDir)
        if (n <= 0) return fail("no program path");
        hooks[n] = 0;
        char *s = strrchr(hooks, '/');
        if (!s) return fail("no program folder");
        s[1] = 0;
        gipa = vkcheck_open_custom(argv[1], hooks, lib, sizeof lib);
        if (!gipa) return fail("the driver could not be opened");
        snprintf(lib_path, sizeof lib_path, "%s%s", argv[1], lib);
        char real[PATH_MAX];  // (maps names the file by its resolved path: /data/user/0 is a link to /data/data)
        if (realpath(lib_path, real)) snprintf(lib_path, sizeof lib_path, "%s", real);
    } else {
        void *h = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
        gipa = h ? (PFN_vkGetInstanceProcAddr)dlsym(h, "vkGetInstanceProcAddr") : NULL;
        if (!gipa) return fail("libvulkan.so not usable");
    }
    volkInitializeCustom(gipa);
    uint32_t cap;
    bool force_old;
    vkcheck_switch(&cap, &force_old);
    VkApplicationInfo app = {.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .pApplicationName = "LARecomp probe", .apiVersion = cap};
    VkInstanceCreateInfo ci = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app};
    VkInstance inst;
    if (vkCreateInstance(&ci, NULL, &inst) != VK_SUCCESS) return fail("no Vulkan instance");
    volkLoadInstance(inst);
    if (lib_path[0] && !mapped(lib_path)) return fail("the driver's library did not load");
    uint32_t inst_api = VK_API_VERSION_1_0;
    if (vkEnumerateInstanceVersion) vkEnumerateInstanceVersion(&inst_api);
    uint32_t n = 0;
    vkEnumeratePhysicalDevices(inst, &n, NULL);
    if (!n) {
        printf("gpu -\napi 0.0.0\nat 0.0\nusable 0\nmissing a GPU\n");
        return 0;
    }
    VkPhysicalDevice pd[8];
    if (n > 8) n = 8;
    vkEnumeratePhysicalDevices(inst, &n, pd);
    int pick = -1;
    VkCheck best = {0};
    VkPhysicalDeviceProperties bp = {0};
    for (uint32_t i = 0; i < n; i++) {
        VkPhysicalDeviceProperties p;
        vkGetPhysicalDeviceProperties(pd[i], &p);
        VkCheck c;
        vkcheck_device(pd[i], &p, inst_api, cap, force_old, &c);
        if (pick < 0 || (c.usable && !best.usable) || (c.usable == best.usable && c.api > best.api))
            pick = (int)i, best = c, bp = p;
    }
    printf("gpu %s\napi %u.%u.%u\nat %u.%u\nusable %d\nmissing %s\n", bp.deviceName, VK_API_VERSION_MAJOR(bp.apiVersion),
           VK_API_VERSION_MINOR(bp.apiVersion), VK_API_VERSION_PATCH(bp.apiVersion), VK_API_VERSION_MAJOR(best.api),
           VK_API_VERSION_MINOR(best.api), best.usable ? 1 : 0, best.missing);
    vkDestroyInstance(inst, NULL);
    return 0;
}
