/* Isolated ARM64 fixture: owns its mmap explicitly; NewDirectByteBuffer has no Java unmap cleaner. */
#include <jni.h>
#include <stddef.h>
extern void *mmap(void *, size_t, int, int, int, long);
extern int munmap(void *, size_t);
JNIEXPORT jobject JNICALL Java_org_dom_iimodeli_stage2_NativeMapping_map(JNIEnv *env, jclass type, jint fd, jlong size) {
    (void)type;
    if (fd < 0 || size <= 0 || size > 2147483647) return 0;
    void *data = mmap(0, (size_t)size, 1 /* PROT_READ */, 1 /* MAP_SHARED */, fd, 0);
    if (data == (void *)-1) return 0;
    jobject buffer = (*env)->NewDirectByteBuffer(env, data, size);
    if (!buffer) munmap(data, (size_t)size);
    return buffer;
}
JNIEXPORT void JNICALL Java_org_dom_iimodeli_stage2_NativeMapping_unmap(JNIEnv *env, jclass type, jobject buffer) {
    (void)type;
    void *data = (*env)->GetDirectBufferAddress(env, buffer);
    jlong size = (*env)->GetDirectBufferCapacity(env, buffer);
    if (data && size > 0 && munmap(data, (size_t)size) != 0)
        (*env)->ThrowNew(env, (*env)->FindClass(env, "java/lang/IllegalStateException"), "munmap failed");
}
