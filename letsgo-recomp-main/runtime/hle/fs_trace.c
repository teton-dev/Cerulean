// The game's file opens that fail, logged (issue #3: a crash in nn::fs::detail::FileAccessor::Read with a null file,
// on the loading thread while an area loads, at random). The game's files are opened by the SDK inside the game from
// the RomFS tables it holds (no request per open reaches services/fs.c), so a failed open was invisible: these wrap
// the game's calls into the SDK (imports of main, bound by name) and log the path, the result and the caller. A read,
// size query or close on a handle that was never opened is logged with the last failed open on that thread, then
// the SDK's own function runs as before (nothing is changed: the log only names what the game asked for).
#include <stdatomic.h>
#include <string.h>

#include "../hle.h"

static void call_sdk(Cpu *c, const char *name, _Atomic uint64_t *cache) {
    uint64_t a = atomic_load_explicit(cache, memory_order_relaxed);
    if (!a) {
        a = loader_find_symbol(name);
        if (!a) FATAL("fs_trace: no SDK implementation of %s\n", name);
        atomic_store_explicit(cache, a, memory_order_relaxed);
    }
    guest_call(c, a);  // (keeps x30)
}

#define CALL(sym)                                    \
    do {                                             \
        static _Atomic uint64_t a_;                  \
        call_sdk(c, sym, &a_);                       \
    } while (0)

// (the result as the Switch shows it: 2000 + module - description)
static void result_text(uint32_t r, char *out, size_t n) {
    snprintf(out, n, "%04u-%04u", 2000 + (r & 0x1FF), (r >> 9) & 0x1FFF);
}

// The last failed open on this thread (the read that follows a failed open runs on the thread that opened)
static __thread char t_last_path[256];
static __thread uint64_t t_last_lr;
static __thread uint32_t t_last_result;

// Failures logged: the first 256 (a game that probes for optional files fails opens on purpose), then a count at
// each power of two.
static _Atomic uint32_t g_failed;

static void copy_guest_str(char *out, size_t n, uint64_t p) {
    if (!p) { strlcpy(out, "(null)", n); return; }
    const char *s = (const char *)(uintptr_t)p;
    size_t i = 0;
    while (i + 1 < n && s[i]) { out[i] = s[i]; i++; }
    out[i] = 0;
}

// nn::fs::OpenFile(FileHandle *out, const char *path, int mode)
HLE_FUNC("_ZN2nn2fs8OpenFileEPNS0_10FileHandleEPKci", fs_trace_open) {
    uint64_t lr = c->x[30], path = c->x[1];
    int mode = (int)c->x[2];
    CALL("_ZN2nn2fs8OpenFileEPNS0_10FileHandleEPKci");
    uint32_t r = (uint32_t)c->x[0];
    if (!r) return;
    copy_guest_str(t_last_path, sizeof t_last_path, path);
    t_last_lr = lr, t_last_result = r;
    uint32_t n = atomic_fetch_add_explicit(&g_failed, 1, memory_order_relaxed) + 1;
    if (n <= 256 || !(n & (n - 1))) {
        char rt[16];
        result_text(r, rt, sizeof rt);
        LOG("[fs] open failed: %s (mode %d) -> %s (%#x) from lr %llx [%u failed so far]\n", t_last_path, mode, rt, r,
            (unsigned long long)lr, n);
    }
}

static void null_handle(const char *what, uint64_t lr) {
    char rt[16];
    result_text(t_last_result, rt, sizeof rt);
    LOG("[fs] %s on a file that was never opened (handle 0) from lr %llx; this thread's last failed open: %s -> %s "
        "from lr %llx\n", what, (unsigned long long)lr, t_last_path[0] ? t_last_path : "(none)", t_last_result ? rt : "-",
        (unsigned long long)t_last_lr);
}

// nn::fs::ReadFile(FileHandle, long offset, void *buffer, size_t size)
HLE_FUNC("_ZN2nn2fs8ReadFileENS0_10FileHandleElPvm", fs_trace_read) {
    if (!c->x[0]) null_handle("ReadFile", c->x[30]);
    CALL("_ZN2nn2fs8ReadFileENS0_10FileHandleElPvm");
}

// nn::fs::ReadFile(size_t *read, FileHandle, long offset, void *buffer, size_t size)
HLE_FUNC("_ZN2nn2fs8ReadFileEPmNS0_10FileHandleElPvm", fs_trace_read_n) {
    if (!c->x[1]) null_handle("ReadFile", c->x[30]);
    CALL("_ZN2nn2fs8ReadFileEPmNS0_10FileHandleElPvm");
}

// nn::fs::GetFileSize(long *size, FileHandle)
HLE_FUNC("_ZN2nn2fs11GetFileSizeEPlNS0_10FileHandleE", fs_trace_size) {
    if (!c->x[1]) null_handle("GetFileSize", c->x[30]);
    CALL("_ZN2nn2fs11GetFileSizeEPlNS0_10FileHandleE");
}

// nn::fs::CloseFile(FileHandle)
HLE_FUNC("_ZN2nn2fs9CloseFileENS0_10FileHandleE", fs_trace_close) {
    if (!c->x[0]) null_handle("CloseFile", c->x[30]);
    CALL("_ZN2nn2fs9CloseFileENS0_10FileHandleE");
}
