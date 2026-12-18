#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef RENAME_NOREPLACE
#define RENAME_NOREPLACE 1U
#endif

// Standard UTF-8 bytes from Kotlin: JNI modified UTF-8 would corrupt supplementary characters.
static int copy_path(JNIEnv *env, jbyteArray bytes, char *out, jsize capacity) {
    if (!bytes) return EINVAL;
    const jsize len = (*env)->GetArrayLength(env, bytes);
    if (len <= 0 || len >= capacity) return ENAMETOOLONG;
    (*env)->GetByteArrayRegion(env, bytes, 0, len, (jbyte *)out);
    if ((*env)->ExceptionCheck(env) || memchr(out, 0, len)) return EINVAL;
    out[len] = 0;
    return 0;
}

JNIEXPORT jint JNICALL
Java_app_daiyu_android_attachments_ImportPublication_moveExclusive(
        JNIEnv *env, jobject self, jbyteArray staged, jint directory, jbyteArray name) {
    (void)self;
    char source[PATH_MAX], leaf[NAME_MAX + 1];
    int error = copy_path(env, staged, source, sizeof(source));
    if (error) return error;
    error = copy_path(env, name, leaf, sizeof(leaf));
    if (error) return error;
    if (directory < 0 || source[0] != '/' || strchr(leaf, '/') || !strcmp(leaf, ".") || !strcmp(leaf, ".."))
        return EINVAL;
    // Use the already verified destination directory, not a fresh path lookup. No replacing rename fallback.
    return syscall(__NR_renameat2, AT_FDCWD, source, directory, leaf, RENAME_NOREPLACE) == 0 ? 0 : errno;
}
