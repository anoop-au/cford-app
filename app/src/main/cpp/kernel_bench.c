/* Bigger Jackfruit — M2 minimal int8 GEMV kernel vs scalar reference. */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <math.h>

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static long read_vmrss_kb(void) {
    FILE *f = fopen("/proc/self/status", "r");
    if (!f) return -1;
    char line[256];
    long kb = -1;
    while (fgets(line, sizeof(line), f)) {
        if (strncmp(line, "VmRSS:", 6) == 0) {
            sscanf(line + 6, "%ld", &kb);
            break;
        }
    }
    fclose(f);
    return kb;
}

/* y[m] = sum_j W[m,j] * x[j]  with W int8, x int8, acc int32, y int32 */
static void gemv_int8_ref(const int8_t *W, const int8_t *x, int32_t *y, int rows, int cols) {
    for (int i = 0; i < rows; i++) {
        int32_t acc = 0;
        const int8_t *row = W + (size_t)i * (size_t)cols;
        for (int j = 0; j < cols; j++) {
            acc += (int32_t)row[j] * (int32_t)x[j];
        }
        y[i] = acc;
    }
}

/* Same math, slightly different loop order + restrict — still pure C scalar. */
static void gemv_int8_kernel(const int8_t *restrict W, const int8_t *restrict x,
                             int32_t *restrict y, int rows, int cols) {
    for (int i = 0; i < rows; i++) {
        int32_t acc0 = 0;
        const int8_t *row = W + (size_t)i * (size_t)cols;
        int j = 0;
        for (; j + 4 <= cols; j += 4) {
            acc0 += (int32_t)row[j] * (int32_t)x[j];
            acc0 += (int32_t)row[j + 1] * (int32_t)x[j + 1];
            acc0 += (int32_t)row[j + 2] * (int32_t)x[j + 2];
            acc0 += (int32_t)row[j + 3] * (int32_t)x[j + 3];
        }
        for (; j < cols; j++) {
            acc0 += (int32_t)row[j] * (int32_t)x[j];
        }
        y[i] = acc0;
    }
}

static void fill_pattern(int8_t *buf, int n, int seed) {
    uint32_t s = (uint32_t)seed;
    for (int i = 0; i < n; i++) {
        s = s * 1664525u + 1013904223u;
        buf[i] = (int8_t)((s >> 9) & 0xFF);
    }
}

/**
 * Run int8 GEMV bench. Returns malloc'd JSON; caller frees.
 * ops = 2 * rows * cols (mul+add) per repetition counted once for GOPS.
 */
char *jf_kernel_bench_json(int rows, int cols, int repetitions, int warmup) {
    if (rows < 1) rows = 64;
    if (cols < 1) cols = 256;
    if (repetitions < 1) repetitions = 50;
    if (warmup < 0) warmup = 5;
    if (rows > 4096) rows = 4096;
    if (cols > 8192) cols = 8192;
    if (repetitions > 10000) repetitions = 10000;

    size_t w_n = (size_t)rows * (size_t)cols;
    int8_t *W = (int8_t *)malloc(w_n);
    int8_t *x = (int8_t *)malloc((size_t)cols);
    int32_t *y_ref = (int32_t *)malloc((size_t)rows * sizeof(int32_t));
    int32_t *y_ker = (int32_t *)malloc((size_t)rows * sizeof(int32_t));
    char *out = (char *)malloc(2048);
    if (!W || !x || !y_ref || !y_ker || !out) {
        free(W); free(x); free(y_ref); free(y_ker); free(out);
        out = (char *)malloc(128);
        if (out) snprintf(out, 128, "{\"ok\":false,\"error\":\"oom\"}");
        return out;
    }

    fill_pattern(W, (int)w_n, 0xC0FFEE);
    fill_pattern(x, cols, 0xBADC0DE);

    long rss_before = read_vmrss_kb();

    gemv_int8_ref(W, x, y_ref, rows, cols);
    gemv_int8_kernel(W, x, y_ker, rows, cols);

    int64_t max_abs_err = 0;
    double sum_sq = 0.0;
    for (int i = 0; i < rows; i++) {
        int64_t d = (int64_t)y_ker[i] - (int64_t)y_ref[i];
        if (d < 0) d = -d;
        if (d > max_abs_err) max_abs_err = d;
        sum_sq += (double)d * (double)d;
    }
    double rmse = sqrt(sum_sq / (double)rows);
    int correct = (max_abs_err == 0);

    for (int i = 0; i < warmup; i++) {
        gemv_int8_kernel(W, x, y_ker, rows, cols);
    }

    int64_t t0 = now_ns();
    for (int r = 0; r < repetitions; r++) {
        gemv_int8_kernel(W, x, y_ker, rows, cols);
    }
    int64_t t1 = now_ns();

    /* Scalar ref timing for comparison */
    for (int i = 0; i < warmup; i++) {
        gemv_int8_ref(W, x, y_ref, rows, cols);
    }
    int64_t r0 = now_ns();
    for (int r = 0; r < repetitions; r++) {
        gemv_int8_ref(W, x, y_ref, rows, cols);
    }
    int64_t r1 = now_ns();

    long rss_after = read_vmrss_kb();
    double kernel_ms = (double)(t1 - t0) / 1.0e6;
    double ref_ms = (double)(r1 - r0) / 1.0e6;
    double per_iter_ns = (double)(t1 - t0) / (double)repetitions;
    double ops = 2.0 * (double)rows * (double)cols; /* mul+add */
    double gops = (ops * (double)repetitions) / ((double)(t1 - t0) + 1.0) * 1.0e9 / 1.0e9;
    /* bytes touched ~ W + x + y per iter */
    double bytes = (double)w_n + (double)cols + (double)rows * 4.0;
    double gbps = (bytes * (double)repetitions) / ((double)(t1 - t0) + 1.0) * 1.0e9 / 1.0e9;

    snprintf(out, 2048,
             "{"
             "\"ok\":true,"
             "\"probe\":\"m2_kernel\","
             "\"kernel\":\"int8_gemv\","
             "\"rows\":%d,\"cols\":%d,\"warmup\":%d,\"repetitions\":%d,"
             "\"correct\":%s,\"max_abs_err\":%lld,\"rmse\":%.6g,"
             "\"kernel_total_ms\":%.4f,\"ref_total_ms\":%.4f,"
             "\"kernel_per_iter_ns\":%.2f,"
             "\"effective_gops\":%.4f,\"effective_gbps\":%.4f,"
             "\"vmrss_kb_before\":%ld,\"vmrss_kb_after\":%ld,\"vmrss_delta_kb\":%ld,"
             "\"notes\":\"Scalar C kernel proof — not NPU/GPU placement\""
             "}",
             rows, cols, warmup, repetitions,
             correct ? "true" : "false",
             (long long)max_abs_err, rmse,
             kernel_ms, ref_ms,
             per_iter_ns,
             gops, gbps,
             rss_before, rss_after,
             (rss_after >= 0 && rss_before >= 0) ? (rss_after - rss_before) : 0L);

    free(W);
    free(x);
    free(y_ref);
    free(y_ker);
    return out;
}
