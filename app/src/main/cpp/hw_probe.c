/* Bigger Jackfruit — M1 SM8850 hardware capability probe (userspace only). */
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/auxv.h>
#include <sys/system_properties.h>

#ifndef AT_HWCAP
#define AT_HWCAP 16
#endif
#ifndef AT_HWCAP2
#define AT_HWCAP2 26
#endif

/* AArch64 HWCAP bits (linux/uapi/asm/hwcap.h) */
#ifndef HWCAP_ASIMD
#define HWCAP_ASIMD        (1 << 1)
#endif
#ifndef HWCAP_FPHP
#define HWCAP_FPHP         (1 << 9)
#endif
#ifndef HWCAP_ASIMDHP
#define HWCAP_ASIMDHP      (1 << 10)
#endif
#ifndef HWCAP_ASIMDDP
#define HWCAP_ASIMDDP      (1 << 20)
#endif
#ifndef HWCAP_SVE
#define HWCAP_SVE          (1 << 22)
#endif
#ifndef HWCAP2_I8MM
#define HWCAP2_I8MM        (1 << 13)
#endif
#ifndef HWCAP2_BF16
#define HWCAP2_BF16        (1 << 14)
#endif
#ifndef HWCAP2_SME
#define HWCAP2_SME         (1 << 23)
#endif

typedef struct {
    const char *name;
    int available;
    char detail[128];
} LibProbe;

static int probe_lib(const char *name, char *detail, size_t detail_sz) {
    void *h = dlopen(name, RTLD_NOW | RTLD_LOCAL);
    if (!h) {
        const char *err = dlerror();
        snprintf(detail, detail_sz, "%s", err ? err : "dlopen failed");
        return 0;
    }
    /* Light touch: resolve a common symbol if present; absence is OK. */
    (void)dlsym(h, "rpcmem_alloc");
    (void)dlsym(h, "QnnInterface_getProviders");
    (void)dlsym(h, "clGetPlatformIDs");
    snprintf(detail, detail_sz, "dlopen ok");
    dlclose(h);
    return 1;
}

static void append_json_escape(char *dst, size_t dst_sz, const char *src) {
    size_t j = strlen(dst);
    for (size_t i = 0; src[i] && j + 2 < dst_sz; i++) {
        char c = src[i];
        if (c == '"' || c == '\\') {
            if (j + 3 >= dst_sz) break;
            dst[j++] = '\\';
            dst[j++] = c;
            dst[j] = '\0';
        } else if ((unsigned char)c < 0x20) {
            /* skip control */
        } else {
            dst[j++] = c;
            dst[j] = '\0';
        }
    }
}

/**
 * Build a JSON object describing libraries and CPU ISA visible to Android userspace.
 * Caller frees with free().
 */
char *jf_hw_probe_json(void) {
    static const char *libs[] = {
        "libcdsprpc.so",
        "libQnnHtp.so",
        "libQnnHtpV81Stub.so",
        "libQnnSystem.so",
        "libOpenCL.so",
        "libLiteRtDispatch_Qualcomm.so",
        NULL
    };

    char *out = (char *)malloc(8192);
    if (!out) return NULL;
    out[0] = '\0';

    unsigned long hwcap = getauxval(AT_HWCAP);
    unsigned long hwcap2 = getauxval(AT_HWCAP2);

    char prop_soc[PROP_VALUE_MAX] = {0};
    char prop_abi[PROP_VALUE_MAX] = {0};
    char prop_model[PROP_VALUE_MAX] = {0};
    __system_property_get("ro.soc.model", prop_soc);
    __system_property_get("ro.product.cpu.abi", prop_abi);
    __system_property_get("ro.product.model", prop_model);

    long nproc = sysconf(_SC_NPROCESSORS_CONF);
    long nproc_on = sysconf(_SC_NPROCESSORS_ONLN);

    snprintf(out, 8192,
             "{\"probe\":\"m1_hw\",\"process_abi\":\"arm64-v8a\","
             "\"ro_soc_model\":\"%s\",\"ro_product_model\":\"%s\",\"ro_cpu_abi\":\"%s\","
             "\"nproc_conf\":%ld,\"nproc_onln\":%ld,"
             "\"hwcap\":%lu,\"hwcap2\":%lu,"
             "\"isa\":{"
             "\"neon_asimd\":%s,"
             "\"fp16\":%s,"
             "\"dotprod_asimddp\":%s,"
             "\"i8mm\":%s,"
             "\"bf16\":%s,"
             "\"sve\":%s,"
             "\"sme\":%s"
             "},\"libraries\":[",
             prop_soc, prop_model, prop_abi,
             nproc, nproc_on,
             hwcap, hwcap2,
             (hwcap & HWCAP_ASIMD) ? "true" : "false",
             ((hwcap & HWCAP_FPHP) || (hwcap & HWCAP_ASIMDHP)) ? "true" : "false",
             (hwcap & HWCAP_ASIMDDP) ? "true" : "false",
             (hwcap2 & HWCAP2_I8MM) ? "true" : "false",
             (hwcap2 & HWCAP2_BF16) ? "true" : "false",
             (hwcap & HWCAP_SVE) ? "true" : "false",
             (hwcap2 & HWCAP2_SME) ? "true" : "false");

    for (int i = 0; libs[i]; i++) {
        char detail[128];
        int ok = probe_lib(libs[i], detail, sizeof(detail));
        char piece[256];
        char esc[160];
        esc[0] = '\0';
        append_json_escape(esc, sizeof(esc), detail);
        snprintf(piece, sizeof(piece),
                 "%s{\"name\":\"%s\",\"available\":%s,\"detail\":\"%s\"}",
                 i ? "," : "", libs[i], ok ? "true" : "false", esc);
        if (strlen(out) + strlen(piece) + 4 < 8192) {
            strcat(out, piece);
        }
    }
    strcat(out, "],\"notes\":\"Userspace dlopen only — availability ≠ NPU execution proof\"}");
    return out;
}
