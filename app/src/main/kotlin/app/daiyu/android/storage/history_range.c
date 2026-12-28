#include <jni.h>
#include <string.h>

// The lease serializes the writer and its restore scratch. No pointers leave
// this call. Bound each nested pair; perform no blocking work while pinned.
JNIEXPORT jint JNICALL Java_app_daiyu_android_storage_HistoryRange_identical(
        JNIEnv *env, jobject self, jbyteArray a, jint x, jbyteArray b, jint y, jint n) {
    (void) self;
    if (!a || !b || n <= 0 || n > 4 * 1024 * 1024 || x < 0 || y < 0 ||
            x > (*env)->GetArrayLength(env, a) - n || y > (*env)->GetArrayLength(env, b) - n) return -1;
    while (n > 0) {
        const jint step = n < 128 * 1024 ? n : 128 * 1024;
        jboolean copy_a = JNI_FALSE, copy_b = JNI_FALSE;
        jbyte *left = (*env)->GetPrimitiveArrayCritical(env, a, &copy_a);
        if (!left) return -1;
        jbyte *right = copy_a ? NULL : (*env)->GetPrimitiveArrayCritical(env, b, &copy_b);
        jint result = -1;
        if (right) {
            if (!copy_b) result = memcmp(left + x, right + y, (size_t)step) == 0 ? 1 : 0;
            (*env)->ReleasePrimitiveArrayCritical(env, b, right, JNI_ABORT);
        }
        (*env)->ReleasePrimitiveArrayCritical(env, a, left, JNI_ABORT);
        if (result != 1) return result;
        n -= step;
        x += step;
        y += step;
    }
    return 1;
}

#include <stdint.h>

// Projection only. Delete runs of printable ASCII *inside* direct string
// elements of a segment's canonical protocol array. Keep every delimiter,
// escape, control byte and UTF-8 sequence for the strict readers. Never join
// two high bytes across removed ASCII (that could repair malformed UTF-8).
// False negatives, including a key split across slabs, cost only time.
static int plain_run(const unsigned char *p) {
    uint64_t v;
    memcpy(&v, p, sizeof(v));
    const uint64_t unit = UINT64_C(0x0101010101010101), high = unit * 128;
    uint64_t quote = v ^ (unit * '"'), slash = v ^ (unit * '\\');
    return !((v | (v - unit * 32) | ((quote - unit) & ~quote) |
              ((slash - unit) & ~slash)) & high);
}

// Same automaton for the in-place stream and a read-only mapped source.
static jlong project_bytes(const unsigned char *p, int n, int state, unsigned char *dst, int capacity) {
    enum { STRING = 1, ESCAPE = 2, PROTOCOL = 4, PLAIN = 8, DISABLED = 16 };
    unsigned flags = (unsigned)state & 31, depth = (unsigned)state >> 8;
    unsigned hex_left = ((unsigned)state >> 5) & 7;
    int out = 0, i = 0;
    static const char key[] = "\"protocol\":[";
    while (i < n) {
        if (flags & DISABLED) {
            if (n - i > capacity - out) return -1;
            memmove(dst + out, p + i, (size_t)(n - i));
            out += n - i;
            break;
        }
        if ((flags & PLAIN) && n - i >= 8 && plain_run(p + i)) {
            i += 8;
            continue;
        }
        unsigned char c = p[i];
        if (!(flags & STRING) && depth == 2 && c == '"' && n - i >= (int)sizeof(key) - 1 &&
                !memcmp(p + i, key, sizeof(key) - 1)) {
            if ((int)sizeof(key) - 1 > capacity - out) return -1;
            memmove(dst + out, p + i, sizeof(key) - 1);
            i += sizeof(key) - 1;
            out += sizeof(key) - 1;
            flags = PROTOCOL;
            depth++;
            continue;
        }
        if (out >= capacity) return -1;
        dst[out++] = c;
        i++;
        if (flags & STRING) {
            flags &= ~PLAIN;
            // skipValue does not check every control on all runtimes. Never
            // hand the shared projection a bad escape, including at slab seams.
            if (c < 32) goto malformed;
            if (hex_left) {
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) goto malformed;
                hex_left--;
            } else if (flags & ESCAPE) {
                flags &= ~ESCAPE;
                if (c == 'u') hex_left = 4;
                else if (!strchr("\"\\/bfnrt", c)) goto malformed;
            } else if (c == '\\') flags |= ESCAPE;
            else if (c == '"') flags &= ~STRING;
            else if (depth == 3 && (flags & PROTOCOL) && c >= 32 && c < 128) flags |= PLAIN;
        } else if (c == '"') flags |= STRING;
        else if (c == '{' || c == '[') {
            if (++depth > 256) flags = DISABLED;
        } else if (c == '}' || c == ']') {
            if (!depth) flags = DISABLED;
            else if (--depth < 3) flags &= ~PROTOCOL;
        }
    }
    return ((jlong)((depth << 8) | (hex_left << 5) | flags) << 32) | out;
malformed:
    return -2;
}

JNIEXPORT jlong JNICALL Java_app_daiyu_android_storage_HistoryRange_project(
        JNIEnv *env, jobject self, jbyteArray buffer, jint offset, jint n, jint state) {
    (void) self;
    if (!buffer || offset < 0 || n <= 0 || n > 65536 ||
            offset > (*env)->GetArrayLength(env, buffer) - n || state < 0) return -1;
    jbyte *base = (*env)->GetPrimitiveArrayCritical(env, buffer, NULL);
    if (!base) return -1;
    unsigned char *p = (unsigned char *)base + offset;
    jlong result = project_bytes(p, n, state, p, n);
    (*env)->ReleasePrimitiveArrayCritical(env, buffer, base, result < 0 ? JNI_ABORT : 0);
    return result;
}

// Read only SQLite's scoped copy. No managed array is pinned while faulting in
// the source. Overflow abandons this candidate; the original slab path restarts.
JNIEXPORT jlong JNICALL Java_app_daiyu_android_storage_HistoryRange_projectCopy(
        JNIEnv *env, jobject self, jobject source, jint start, jint n, jint state,
        jbyteArray target, jint used) {
    (void) self;
    if (!source || !target || start < 0 || n < 1 || n > 262144 || state < 0 || used < 0 ||
        used > 8192 || (*env)->GetArrayLength(env, target) != 8192) return -1;
    jlong length = (*env)->GetDirectBufferCapacity(env, source);
    const unsigned char *p = (*env)->GetDirectBufferAddress(env, source);
    if (!p || length < 1048576 || length > 8388608 || start > length - n) return -1;
    unsigned char out[8192];
    jlong result = project_bytes(p + start, n, state, out, 8192 - used);
    if (result >= 0 && (jint)result > 0)
        (*env)->SetByteArrayRegion(env, target, used, (jint)result, (const jbyte *)out);
    return result;
}

#include <android/sharedmem.h>
#include <sys/mman.h>

// Only a read-only SQLite BLOB copy, held open by the immediate Kotlin caller.
// Raw reads use one descriptor for one column; the projection cap stays 8 MiB.
#define MAX_SQL_COPY (32 * 1024 * 1024)
// Reject unknown/mismatched sizes, never map an app database or arbitrary path.
JNIEXPORT jobject JNICALL Java_app_daiyu_android_storage_HistoryRange_mapCopy(
        JNIEnv *env, jobject self, jint fd, jint length) {
    (void) self;
    if (fd < 0 || length < 1048576 || length > MAX_SQL_COPY ||
        ASharedMemory_getSize(fd) != (size_t)length) return NULL;
    void *p = mmap(NULL, (size_t)length, PROT_READ, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) return NULL;
    jobject result = (*env)->NewDirectByteBuffer(env, p, length);
    if (!result) munmap(p, (size_t)length);
    return result;
}

JNIEXPORT void JNICALL Java_app_daiyu_android_storage_HistoryRange_unmapCopy(
        JNIEnv *env, jobject self, jobject buffer) {
    (void) self;
    void *p = (*env)->GetDirectBufferAddress(env, buffer);
    jlong n = (*env)->GetDirectBufferCapacity(env, buffer);
    if (p && n >= 1048576 && n <= MAX_SQL_COPY) munmap(p, (size_t)n);
}
