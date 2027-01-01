#define _GNU_SOURCE
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <android/log.h>
#ifdef __ANDROID__
#include <sched.h>
#endif
#include "tinyasr.h"

#define LOG_TAG "ShanTinyASR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static int pin_to_big_cores(void) {
#ifdef __ANDROID__
    int cap[CPU_SETSIZE];
    int n = 0;
    int max = 0;
    int big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) {
            break;
        }
        if (fscanf(f, "%d", &cap[n]) != 1) {
            cap[n] = 0;
        }
        fclose(f);
        if (cap[n] > max) {
            max = cap[n];
        }
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (max > 0 && cap[i] * 10 >= max * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) {
        if (sched_setaffinity(0, sizeof(set), &set) != 0) {
            LOGI("sched_setaffinity failed; continuing unpinned");
            return 0;
        }
        LOGI("Pinned tinyasr thread to %d big cores (of %d)", big, n);
    }
    return big;
#else
    return 0;
#endif
}

static void set_err(JNIEnv *env, jobjectArray errOut, const char *msg) {
    if (errOut == NULL || msg == NULL) {
        return;
    }
    if ((*env)->GetArrayLength(env, errOut) <= 0) {
        return;
    }
    char safe[512];
    size_t i = 0;
    for (; msg[i] != '\0' && i + 1 < sizeof(safe); i++) {
        unsigned char ch = (unsigned char)msg[i];
        safe[i] = (ch >= 0x20 && ch <= 0x7E) ? (char)ch : '?';
    }
    safe[i] = '\0';
    jstring js = (*env)->NewStringUTF(env, safe);
    if (js != NULL) {
        (*env)->SetObjectArrayElement(env, errOut, 0, js);
        (*env)->DeleteLocalRef(env, js);
    }
}

typedef struct {
    char *data;
    size_t len;
    size_t cap;
} ByteBuf;

static int buf_append(ByteBuf *b, const char *s, size_t n) {
    if (n == 0) {
        return 1;
    }
    if (n > SIZE_MAX - b->len - 2) {
        return 0;
    }
    size_t need = b->len + n + 2;
    if (need > b->cap) {
        size_t new_cap = b->cap == 0 ? 4096 : b->cap;
        while (new_cap < need) {
            if (new_cap > SIZE_MAX / 2) {
                new_cap = need;
                break;
            }
            new_cap *= 2;
        }
        char *p = (char *)realloc(b->data, new_cap);
        if (p == NULL) {
            return 0;
        }
        b->data = p;
        b->cap = new_cap;
    }
    memcpy(b->data + b->len, s, n);
    b->len += n;
    b->data[b->len] = '\0';
    return 1;
}

JNIEXPORT jint JNICALL
Java_com_sainaw_mm_board_ShanOfflineEngine_nativeVersion(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)tinyasr_version();
}

JNIEXPORT jlong JNICALL
Java_com_sainaw_mm_board_ShanOfflineEngine_nativeLoad(
        JNIEnv *env, jclass clazz, jstring asrPathJ, jstring vadPathJ, jobjectArray errOutJ) {
    (void)clazz;
    if (asrPathJ == NULL || vadPathJ == NULL) {
        set_err(env, errOutJ, "Model paths cannot be null");
        return 0;
    }
    const char *asrPath = (*env)->GetStringUTFChars(env, asrPathJ, NULL);
    const char *vadPath = (*env)->GetStringUTFChars(env, vadPathJ, NULL);
    if (asrPath == NULL || vadPath == NULL) {
        if (asrPath != NULL) (*env)->ReleaseStringUTFChars(env, asrPathJ, asrPath);
        if (vadPath != NULL) (*env)->ReleaseStringUTFChars(env, vadPathJ, vadPath);
        set_err(env, errOutJ, "Failed to read model path strings");
        return 0;
    }

    char err[512];
    err[0] = '\0';
    tinyasr_models *m = tinyasr_load_file(asrPath, vadPath, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, asrPathJ, asrPath);
    (*env)->ReleaseStringUTFChars(env, vadPathJ, vadPath);

    if (m == NULL) {
        LOGE("tinyasr_load_file failed: %s", err);
        set_err(env, errOutJ, err[0] ? err : "tinyasr_load_file returned NULL");
        return 0;
    }

    int big = pin_to_big_cores();
    tinyasr_set_threads(m, big > 0 ? (uint32_t)big : 1);
    LOGI("Loaded tinyasr v%u (chunk_ms=%u, langs=%u)",
         tinyasr_version(), tinyasr_chunk_ms(m), tinyasr_lang_count(m));
    return (jlong)(uintptr_t)m;
}

JNIEXPORT jobjectArray JNICALL
Java_com_sainaw_mm_board_ShanOfflineEngine_nativeGetLanguages(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    if (strCls == NULL) {
        return NULL;
    }
    if (handle == 0) {
        return (*env)->NewObjectArray(env, 0, strCls, NULL);
    }
    const tinyasr_models *m = (const tinyasr_models *)(uintptr_t)handle;
    uint32_t count = tinyasr_lang_count(m);
    jobjectArray arr = (*env)->NewObjectArray(env, (jsize)count, strCls, NULL);
    if (arr == NULL) {
        return NULL;
    }
    for (uint32_t i = 0; i < count; i++) {
        const char *code = tinyasr_lang(m, i);
        if (code != NULL) {
            jstring js = (*env)->NewStringUTF(env, code);
            if (js != NULL) {
                (*env)->SetObjectArrayElement(env, arr, (jsize)i, js);
                (*env)->DeleteLocalRef(env, js);
            }
        }
    }
    return arr;
}

JNIEXPORT jbyteArray JNICALL
Java_com_sainaw_mm_board_ShanOfflineEngine_nativeTranscribe(
        JNIEnv *env, jclass clazz, jlong handle, jstring langJ, jint beamJ,
        jfloatArray pcmJ, jint lengthJ, jobjectArray errOutJ) {
    (void)clazz;
    if (handle == 0 || langJ == NULL || pcmJ == NULL || lengthJ <= 0) {
        set_err(env, errOutJ, "Invalid transcribe arguments");
        return NULL;
    }
    jsize arrLen = (*env)->GetArrayLength(env, pcmJ);
    if (arrLen <= 0) {
        return (*env)->NewByteArray(env, 0);
    }
    size_t total = (size_t)(lengthJ < arrLen ? lengthJ : arrLen);

    const char *lang = (*env)->GetStringUTFChars(env, langJ, NULL);
    if (lang == NULL) {
        set_err(env, errOutJ, "Failed to read lang string");
        return NULL;
    }

    const tinyasr_models *m = (const tinyasr_models *)(uintptr_t)handle;
    char err[512];
    err[0] = '\0';
    tinyasr_file *f = tinyasr_file_new(m, lang, (uint32_t)(beamJ < 0 ? 0 : beamJ), err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, langJ, lang);
    if (f == NULL) {
        LOGE("tinyasr_file_new failed: %s", err);
        set_err(env, errOutJ, err[0] ? err : "tinyasr_file_new returned NULL");
        return NULL;
    }

    jfloat *pcm = (*env)->GetFloatArrayElements(env, pcmJ, NULL);
    if (pcm == NULL) {
        tinyasr_file_free(f);
        set_err(env, errOutJ, "Failed to access PCM buffer");
        return NULL;
    }

    ByteBuf out = {NULL, 0, 0};
    int oom = 0;
    size_t offset = 0;
    const size_t chunk = 80000; /* 5 s at 16 kHz */

    while (offset < total) {
        size_t n = total - offset;
        if (n > chunk) {
            n = chunk;
        }
        tinyasr_file_push(f, pcm + offset, n);
        offset += n;
        const char *js;
        while ((js = tinyasr_file_next(f)) != NULL) {
            size_t jl = strlen(js);
            if (jl > 0 && (!buf_append(&out, js, jl) || !buf_append(&out, "\n", 1))) {
                oom = 1;
                break;
            }
        }
        if (oom) {
            break;
        }
    }
    (*env)->ReleaseFloatArrayElements(env, pcmJ, pcm, JNI_ABORT);

    if (!oom) {
        tinyasr_file_finish(f);
        const char *js;
        while ((js = tinyasr_file_next(f)) != NULL) {
            size_t jl = strlen(js);
            if (jl > 0 && (!buf_append(&out, js, jl) || !buf_append(&out, "\n", 1))) {
                oom = 1;
                break;
            }
        }
    }
    tinyasr_file_free(f);

    if (oom) {
        free(out.data);
        set_err(env, errOutJ, "Out of memory collecting transcript");
        return NULL;
    }

    jbyteArray res = (*env)->NewByteArray(env, (jsize)out.len);
    if (res != NULL && out.len > 0) {
        (*env)->SetByteArrayRegion(env, res, 0, (jsize)out.len, (const jbyte *)out.data);
    }
    free(out.data);
    return res;
}

JNIEXPORT void JNICALL
Java_com_sainaw_mm_board_ShanOfflineEngine_nativeFree(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (handle != 0) {
        tinyasr_free((tinyasr_models *)(uintptr_t)handle);
    }
}
