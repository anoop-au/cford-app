/* Bigger Jackfruit JNI bridge — runs inside :ai process only. */
#include <jni.h>
#include <stdlib.h>
#include <string.h>

extern char *jf_hw_probe_json(void);
extern char *jf_kernel_bench_json(int rows, int cols, int repetitions, int warmup);

static jstring adopt_c_string(JNIEnv *env, char *s) {
    if (!s) {
        return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"null\"}");
    }
    jstring js = (*env)->NewStringUTF(env, s);
    free(s);
    return js;
}

JNIEXPORT jstring JNICALL
Java_com_example_litertsm8850_litert_JackfruitNativeEngine_nativeHwProbe(
        JNIEnv *env, jclass clazz) {
    (void)clazz;
    return adopt_c_string(env, jf_hw_probe_json());
}

JNIEXPORT jstring JNICALL
Java_com_example_litertsm8850_litert_JackfruitNativeEngine_nativeKernelBench(
        JNIEnv *env, jclass clazz, jint rows, jint cols, jint repetitions, jint warmup) {
    (void)clazz;
    return adopt_c_string(env, jf_kernel_bench_json((int)rows, (int)cols, (int)repetitions, (int)warmup));
}
