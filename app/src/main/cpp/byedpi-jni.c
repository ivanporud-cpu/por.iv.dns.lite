#include <jni.h>
#include <android/log.h>
#include <arpa/inet.h>
#include <errno.h>
#include <getopt.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

extern int byedpi_entry_main(int argc, char **argv);
extern int __real_connect(int sockfd, const struct sockaddr *addr, socklen_t addrlen);
extern ssize_t __real_sendto(int sockfd, const void *buf, size_t len, int flags,
                             const struct sockaddr *dest_addr, socklen_t addrlen);

static volatile int g_dns_redirect_port = 0;
static volatile int g_block_quic = 0;
static volatile sig_atomic_t g_byedpi_running = 0;

static int is_udp_socket(int sockfd) {
    int sock_type = 0;
    socklen_t optlen = sizeof(sock_type);
    if (getsockopt(sockfd, SOL_SOCKET, SO_TYPE, &sock_type, &optlen) == 0) {
        return sock_type == SOCK_DGRAM;
    }
    return 0;
}

static int is_virtual_dns_ip(const uint8_t ip4[4]) {
    return ip4[0] == 10 && ip4[1] == 215 && ip4[2] == 0 && (ip4[3] == 2 || ip4[3] == 3);
}

static int rewrite_or_block(int sockfd,
                            const struct sockaddr *addr,
                            socklen_t addrlen,
                            struct sockaddr_storage *out_ss,
                            socklen_t *out_len) {
    if (!addr || addrlen < (socklen_t)sizeof(sa_family_t)) return 0;

    int dns_port = g_dns_redirect_port;
    int block_quic = g_block_quic;

    if (addr->sa_family == AF_INET && addrlen >= (socklen_t)sizeof(struct sockaddr_in)) {
        const struct sockaddr_in *sin = (const struct sockaddr_in *)addr;
        uint16_t port = ntohs(sin->sin_port);
        const uint8_t *ip4 = (const uint8_t *)&sin->sin_addr.s_addr;

        if (block_quic && port == 443 && is_udp_socket(sockfd)) {
            return -1;
        }
        if (dns_port > 0 && port == 53 && is_virtual_dns_ip(ip4)) {
            struct sockaddr_in *dst = (struct sockaddr_in *)out_ss;
            memset(dst, 0, sizeof(*dst));
            dst->sin_family = AF_INET;
            dst->sin_port = htons((uint16_t)dns_port);
            dst->sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            *out_len = sizeof(*dst);
            return 1;
        }
    } else if (addr->sa_family == AF_INET6 && addrlen >= (socklen_t)sizeof(struct sockaddr_in6)) {
        const struct sockaddr_in6 *sin6 = (const struct sockaddr_in6 *)addr;
        uint16_t port = ntohs(sin6->sin6_port);

        if (block_quic && port == 443 && is_udp_socket(sockfd)) {
            return -1;
        }
        if (dns_port > 0 && port == 53 && IN6_IS_ADDR_V4MAPPED(&sin6->sin6_addr)) {
            const uint8_t *ip4 = &sin6->sin6_addr.s6_addr[12];
            if (is_virtual_dns_ip(ip4)) {
                struct sockaddr_in6 *dst6 = (struct sockaddr_in6 *)out_ss;
                memcpy(dst6, sin6, sizeof(*dst6));
                dst6->sin6_port = htons((uint16_t)dns_port);
                dst6->sin6_addr.s6_addr[12] = 127;
                dst6->sin6_addr.s6_addr[13] = 0;
                dst6->sin6_addr.s6_addr[14] = 0;
                dst6->sin6_addr.s6_addr[15] = 1;
                *out_len = sizeof(*dst6);
                return 1;
            }
        }
    }
    return 0;
}

int __wrap_connect(int sockfd, const struct sockaddr *addr, socklen_t addrlen) {
    struct sockaddr_storage ss;
    socklen_t out_len = 0;
    int action = rewrite_or_block(sockfd, addr, addrlen, &ss, &out_len);
    if (action < 0) {
        errno = ECONNREFUSED;
        return -1;
    }
    if (action > 0) {
        return __real_connect(sockfd, (const struct sockaddr *)&ss, out_len);
    }
    return __real_connect(sockfd, addr, addrlen);
}

ssize_t __wrap_sendto(int sockfd, const void *buf, size_t len, int flags,
                      const struct sockaddr *dest_addr, socklen_t addrlen) {
    if (dest_addr != NULL && addrlen > 0) {
        struct sockaddr_storage ss;
        socklen_t out_len = 0;
        int action = rewrite_or_block(sockfd, dest_addr, addrlen, &ss, &out_len);
        if (action < 0) {
            errno = ECONNREFUSED;
            return -1;
        }
        if (action > 0) {
            return __real_sendto(sockfd, buf, len, flags, (const struct sockaddr *)&ss, out_len);
        }
    }
    return __real_sendto(sockfd, buf, len, flags, dest_addr, addrlen);
}

JNIEXPORT void JNICALL
Java_ru_muratoptimizer_smartdns_dpi_DpiNativeBridge_nativeConfigureRouting(
        JNIEnv *env, jclass clazz, jint dnsRedirectPort, jboolean blockQuic) {
    g_dns_redirect_port = (int)dnsRedirectPort;
    g_block_quic = blockQuic ? 1 : 0;
}

JNIEXPORT jint JNICALL
Java_ru_muratoptimizer_smartdns_dpi_DpiNativeBridge_nativeRunByeDpi(
        JNIEnv *env, jclass clazz, jobjectArray argsArray) {
    jsize argc = (*env)->GetArrayLength(env, argsArray);
    if (argc <= 0) return -1;

    char **argv = (char **)calloc((size_t)argc + 1, sizeof(char *));
    if (!argv) return -2;

    for (jsize i = 0; i < argc; i++) {
        jstring jstr = (jstring)(*env)->GetObjectArrayElement(env, argsArray, i);
        const char *cstr = jstr ? (*env)->GetStringUTFChars(env, jstr, NULL) : "";
        argv[i] = strdup(cstr ? cstr : "");
        if (jstr) {
            (*env)->ReleaseStringUTFChars(env, jstr, cstr);
            (*env)->DeleteLocalRef(env, jstr);
        }
    }

    optind = 1;
    opterr = 0;
    g_byedpi_running = 1;
    int rc = byedpi_entry_main((int)argc, argv);
    g_byedpi_running = 0;

    for (jsize i = 0; i < argc; i++) {
        free(argv[i]);
    }
    free(argv);
    return (jint)rc;
}

JNIEXPORT void JNICALL
Java_ru_muratoptimizer_smartdns_dpi_DpiNativeBridge_nativeStopByeDpi(
        JNIEnv *env, jclass clazz) {
    if (g_byedpi_running) {
        raise(SIGTERM);
    }
}
