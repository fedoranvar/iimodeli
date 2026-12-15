/* Minimal freestanding Android ARM64 JNI probe. Not a production adapter. */
#include <jni.h>
#include <onnxruntime_c_api.h>

JNIEXPORT jstring JNICALL Java_org_dom_iimodeli_poc_OrtBridge_load(
    JNIEnv *jni, jclass cls, jobject buffer) {
    (void)cls;
    const OrtApiBase *base = OrtGetApiBase();
    const OrtApi *api = base->GetApi(ORT_API_VERSION);
    if (!api) {
        (*jni)->ThrowNew(jni, (*jni)->FindClass(jni, "java/lang/RuntimeException"), "ORT API18 unavailable");
        return 0;
    }
    void *data = (*jni)->GetDirectBufferAddress(jni, buffer);
    jlong size = (*jni)->GetDirectBufferCapacity(jni, buffer);
    OrtEnv *env = 0;
    OrtSessionOptions *opts = 0;
    OrtSession *session = 0;
    OrtStatus *status = 0;
    jstring result = 0;
    size_t count = 0;
    if (!data || size <= 0) {
        (*jni)->ThrowNew(jni, (*jni)->FindClass(jni, "java/lang/RuntimeException"), "direct buffer required");
        return 0;
    }
#define CHECK(call) do { status = (call); if (status) goto done; } while (0)
    CHECK(api->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "iimodeli-poc", &env));
    CHECK(api->CreateSessionOptions(&opts));
    CHECK(api->SetIntraOpNumThreads(opts, 2));
    CHECK(api->SetSessionGraphOptimizationLevel(opts, ORT_DISABLE_ALL));
    CHECK(api->CreateSessionFromArray(env, data, (size_t)size, opts, &session));
    CHECK(api->SessionGetInputCount(session, &count));
    if (count > 0) result = (*jni)->NewStringUTF(jni, base->GetVersionString());
done:
    if (status) {
        (*jni)->ThrowNew(jni, (*jni)->FindClass(jni, "java/lang/RuntimeException"), api->GetErrorMessage(status));
        api->ReleaseStatus(status);
    }
    if (session) api->ReleaseSession(session);
    if (opts) api->ReleaseSessionOptions(opts);
    if (env) api->ReleaseEnv(env);
    return result;
}
