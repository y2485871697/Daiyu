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
