#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"

/* Simple growable UTF-8 buffer so we never truncate long transcripts. */
typedef struct {
    char *data;
    size_t len;
    size_t cap;
} strbuf_t;

static int sb_init(strbuf_t *sb, size_t initial) {
    sb->data = (char *)malloc(initial);
    if (!sb->data) return 0;
    sb->data[0] = '\0';
    sb->len = 0;
    sb->cap = initial;
    return 1;
}

static int sb_append(strbuf_t *sb, const char *s, size_t n) {
    if (n == 0) return 1;
    if (n > SIZE_MAX - sb->len - 1) return 0;
    if (sb->len + n + 1 > sb->cap) {
        size_t next = sb->cap;
        while (next < sb->len + n + 1) {
            if (next > SIZE_MAX / 2) {
                next = sb->len + n + 1;
                break;
            }
            next *= 2;
        }
        char *p = (char *)realloc(sb->data, next);
        if (!p) return 0;
        sb->data = p;
        sb->cap = next;
    }
    memcpy(sb->data + sb->len, s, n);
    sb->len += n;
    sb->data[sb->len] = '\0';
    return 1;
}

static void sb_free(strbuf_t *sb) {
    free(sb->data);
    sb->data = NULL;
    sb->len = 0;
    sb->cap = 0;
}

static void throw_runtime(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls) (*env)->ThrowNew(env, cls, msg ? msg : "tinyasr error");
}

/* Convert true UTF-8 bytes to jstring (avoids Modified UTF-8 issues on 4-byte chars). */
static jstring utf8_to_jstring(JNIEnv *env, const char *data, size_t len) {
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)len);
    if (!bytes) return NULL;
    if (len > 0) {
        (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)len, (const jbyte *)data);
    }
    jclass str_cls = (*env)->FindClass(env, "java/lang/String");
    jmethodID ctor = str_cls ? (*env)->GetMethodID(env, str_cls, "<init>", "([BLjava/lang/String;)V") : NULL;
    jstring charset = (*env)->NewStringUTF(env, "UTF-8");
    jstring out = NULL;
    if (str_cls && ctor && charset) {
        out = (jstring)(*env)->NewObject(env, str_cls, ctor, bytes, charset);
    }
    if (charset) (*env)->DeleteLocalRef(env, charset);
    if (str_cls) (*env)->DeleteLocalRef(env, str_cls);
    (*env)->DeleteLocalRef(env, bytes);
    return out;
}

static int drain_pieces(tinyasr_file *f, strbuf_t *out, int *first) {
    const char *piece;
    while ((piece = tinyasr_file_next(f)) != NULL) {
        if (piece[0] == '\0') continue;
        if (!*first && !sb_append(out, ",", 1)) return 0;
        if (!sb_append(out, piece, strlen(piece))) return 0;
        *first = 0;
    }
    return 1;
}

JNIEXPORT jlong JNICALL
Java_com_groq_voicetyper_offline_tinyasr_TinyAsrNative_nativeLoad(
    JNIEnv *env, jobject thiz, jstring asr_path, jstring vad_path, jint num_threads
) {
    (void)thiz;
    if (!asr_path || !vad_path) {
        throw_runtime(env, "tinyasr paths must not be null");
        return 0;
    }
    const char *c_asr = (*env)->GetStringUTFChars(env, asr_path, NULL);
    const char *c_vad = (*env)->GetStringUTFChars(env, vad_path, NULL);
    if (!c_asr || !c_vad) {
        if (c_asr) (*env)->ReleaseStringUTFChars(env, asr_path, c_asr);
        if (c_vad) (*env)->ReleaseStringUTFChars(env, vad_path, c_vad);
        throw_runtime(env, "Out of memory reading path strings");
        return 0;
    }

    char err[512];
    err[0] = '\0';
    tinyasr_models *m = tinyasr_load_file(c_asr, c_vad, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, asr_path, c_asr);
    (*env)->ReleaseStringUTFChars(env, vad_path, c_vad);

    if (!m) {
        throw_runtime(env, err[0] ? err : "tinyasr_load_file failed");
        return 0;
    }
    if (num_threads > 0) {
        tinyasr_set_threads(m, (uint32_t)num_threads);
    }
    return (jlong)(intptr_t)m;
}

JNIEXPORT jstring JNICALL
Java_com_groq_voicetyper_offline_tinyasr_TinyAsrNative_nativeTranscribeJson(
    JNIEnv *env, jobject thiz, jlong handle, jfloatArray samples, jstring lang, jint beam
) {
    (void)thiz;
    tinyasr_models *m = (tinyasr_models *)(intptr_t)handle;
    if (!m || !samples || !lang) return (*env)->NewStringUTF(env, "[]");

    jsize n = (*env)->GetArrayLength(env, samples);
    if (n <= 0) return (*env)->NewStringUTF(env, "[]");

    const char *c_lang = (*env)->GetStringUTFChars(env, lang, NULL);
    if (!c_lang) return (*env)->NewStringUTF(env, "[]");

    char err[512];
    err[0] = '\0';
    tinyasr_file *f = tinyasr_file_new(m, c_lang, beam > 0 ? (uint32_t)beam : 0, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, lang, c_lang);
    if (!f) {
        throw_runtime(env, err[0] ? err : "tinyasr_file_new failed");
        return NULL;
    }

    jfloat *pcm = (*env)->GetFloatArrayElements(env, samples, NULL);
    if (!pcm) {
        tinyasr_file_free(f);
        throw_runtime(env, "Out of memory reading audio buffer");
        return NULL;
    }

    strbuf_t out;
    if (!sb_init(&out, 4096)) {
        (*env)->ReleaseFloatArrayElements(env, samples, pcm, JNI_ABORT);
        tinyasr_file_free(f);
        throw_runtime(env, "Out of memory allocating transcript buffer");
        return NULL;
    }

    int first = 1;
    int ok = sb_append(&out, "[", 1);
    if (ok) {
        tinyasr_file_push(f, pcm, (size_t)n);
        ok = drain_pieces(f, &out, &first);
    }
    if (ok) {
        tinyasr_file_finish(f);
        ok = drain_pieces(f, &out, &first);
    }
    if (ok) {
        ok = sb_append(&out, "]", 1);
    }

    (*env)->ReleaseFloatArrayElements(env, samples, pcm, JNI_ABORT);
    tinyasr_file_free(f);

    if (!ok) {
        sb_free(&out);
        throw_runtime(env, "Out of memory building transcript JSON");
        return NULL;
    }

    jstring res = utf8_to_jstring(env, out.data, out.len);
    sb_free(&out);
    return res;
}

JNIEXPORT void JNICALL
Java_com_groq_voicetyper_offline_tinyasr_TinyAsrNative_nativeFree(
    JNIEnv *env, jobject thiz, jlong handle
) {
    (void)env;
    (void)thiz;
    tinyasr_models *m = (tinyasr_models *)(intptr_t)handle;
    if (m) tinyasr_free(m);
}
