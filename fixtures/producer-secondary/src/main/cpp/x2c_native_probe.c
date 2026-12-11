/*
 * JNI probe delivered inside the component-showcase plugin payload.
 * Rebuild the checked-in binaries with scripts/build-fixture-native.sh after editing.
 */
#include <jni.h>
#include <unistd.h>

int x2c_native_math_add(int left, int right);

#if defined(__aarch64__)
#define X2C_ABI "arm64-v8a"
#elif defined(__arm__)
#define X2C_ABI "armeabi-v7a"
#elif defined(__x86_64__)
#define X2C_ABI "x86_64"
#elif defined(__i386__)
#define X2C_ABI "x86"
#else
#define X2C_ABI "unknown"
#endif

JNIEXPORT jstring JNICALL
Java_dev_x2c_fixture_secondary_NativeProbe_abi(JNIEnv *env, jclass type) {
    (void) type;
    return (*env)->NewStringUTF(env, X2C_ABI);
}

JNIEXPORT jint JNICALL
Java_dev_x2c_fixture_secondary_NativeProbe_pageSize(JNIEnv *env, jclass type) {
    (void) env;
    (void) type;
    return (jint) sysconf(_SC_PAGESIZE);
}

/* Calls into the sibling library, which the linker resolves through DT_NEEDED. */
JNIEXPORT jint JNICALL
Java_dev_x2c_fixture_secondary_NativeProbe_add(JNIEnv *env, jclass type, jint left, jint right) {
    (void) env;
    (void) type;
    return x2c_native_math_add(left, right);
}

/*
 * FindClass from a native method uses the ClassLoader of the calling class. Resolving a
 * plugin-only class here proves the library is bound to the plugin ClassLoader.
 */
JNIEXPORT jint JNICALL
Java_dev_x2c_fixture_secondary_NativeProbe_callBack(JNIEnv *env, jclass type) {
    (void) type;
    jclass state = (*env)->FindClass(env, "dev/x2c/fixture/secondary/NativeProbe");
    if (state == NULL) return -1;
    jmethodID token = (*env)->GetStaticMethodID(env, state, "token", "()I");
    if (token == NULL) return -2;
    return (*env)->CallStaticIntMethod(env, state, token);
}
