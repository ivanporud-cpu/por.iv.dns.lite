#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <string.h>

typedef int (*hev_main_from_str_fn)(const unsigned char *config_str, unsigned int config_len, int tun_fd);
typedef void (*hev_quit_fn)(void);

static void *g_hev_handle = NULL;
static hev_main_from_str_fn g_hev_main_str = NULL;
static hev_quit_fn g_hev_quit = NULL;

static int ensure_hev_loaded(const char *lib_path) {
    if (g_hev_main_str && g_hev_quit) return 0;

    if (lib_path && lib_path[0] != '\0') {
        g_hev_handle = dlopen(lib_path, RTLD_NOW | RTLD_LOCAL);
    }
    if (!g_hev_handle) {
        g_hev_handle = dlopen("libhev-socks5-tunnel.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (!g_hev_handle) {
        __android_log_print(ANDROID_LOG_ERROR, "HevJNI", "dlopen failed: %s", dlerror());
        return -1;
    }

    g_hev_main_str = (hev_main_from_str_fn)dlsym(g_hev_handle, "hev_socks5_tunnel_main_from_str");
    g_hev_quit = (hev_quit_fn)dlsym(g_hev_handle, "hev_socks5_tunnel_quit");
    if (!g_hev_main_str || !g_hev_quit) {
        __android_log_print(ANDROID_LOG_ERROR, "HevJNI", "dlsym failed: %s", dlerror());
        return -2;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_ru_muratoptimizer_smartdns_dpi_DpiNativeBridge_nativeStartHevTunnel(
        JNIEnv *env, jclass clazz, jstring jLibPath, jstring jYamlConfig, jint tunFd) {
    const char *lib_path = jLibPath ? (*env)->GetStringUTFChars(env, jLibPath, NULL) : NULL;
    const char *yaml = jYamlConfig ? (*env)->GetStringUTFChars(env, jYamlConfig, NULL) : NULL;

    int rc = -1;
    if (yaml && ensure_hev_loaded(lib_path) == 0) {
        rc = g_hev_main_str((const unsigned char *)yaml, (unsigned int)strlen(yaml), (int)tunFd);
    }

    if (jLibPath && lib_path) (*env)->ReleaseStringUTFChars(env, jLibPath, lib_path);
    if (jYamlConfig && yaml) (*env)->ReleaseStringUTFChars(env, jYamlConfig, yaml);
    return (jint)rc;
}

JNIEXPORT void JNICALL
Java_ru_muratoptimizer_smartdns_dpi_DpiNativeBridge_nativeStopHevTunnel(
        JNIEnv *env, jclass clazz) {
    if (g_hev_quit) {
        g_hev_quit();
    }
}
