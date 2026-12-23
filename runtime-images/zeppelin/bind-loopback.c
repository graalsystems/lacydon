/*
 * bind-loopback.c — preloaded (LD_PRELOAD) into the processes of the zeppelin image.
 *
 * Why: Zeppelin 0.12.1 creates its Thrift servers through `new TServerSocket(port)`, WITHOUT
 * an address (RemoteInterpreterEventServer on the server side, RemoteInterpreterServer in each
 * interpreter process): they listen on all interfaces, and NO configuration option
 * changes that address (read in the 0.12.1 bytecode on 2026-09-28;
 * ZEPPELIN_LOCAL_IP only sets the ANNOUNCED address). In local mode everything fits in the
 * container: only loopback is useful.
 *
 * What the library does: a TCP bind() (SOCK_STREAM) on the "any" address
 * (0.0.0.0, or :: for an IPv6 socket) is rewritten to loopback (127.0.0.1, or
 * ::ffff:127.0.0.1 for a dual-stack IPv6 socket, which is what the JVM opens; ::1 if the socket
 * is IPv6 only). Any other bind() (explicit address, UDP, UNIX socket) goes through unchanged.
 * GRAAL_BIND_LOOPBACK=0 disables the rewrite (diagnostics).
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <netinet/in.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>

typedef int (*bind_fn)(int, const struct sockaddr *, socklen_t);

int bind(int fd, const struct sockaddr *addr, socklen_t len) {
    static bind_fn real_bind;
    if (!real_bind) real_bind = (bind_fn)dlsym(RTLD_NEXT, "bind");

    const char *off = getenv("GRAAL_BIND_LOOPBACK");
    int type = 0;
    socklen_t tl = sizeof(type);
    if ((off && strcmp(off, "0") == 0) || addr == NULL
        || getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &tl) != 0 || type != SOCK_STREAM)
        return real_bind(fd, addr, len);

    if (addr->sa_family == AF_INET && len >= (socklen_t)sizeof(struct sockaddr_in)) {
        struct sockaddr_in a;
        memcpy(&a, addr, sizeof(a));
        if (a.sin_addr.s_addr == htonl(INADDR_ANY)) {
            a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            return real_bind(fd, (const struct sockaddr *)&a, sizeof(a));
        }
    } else if (addr->sa_family == AF_INET6 && len >= (socklen_t)sizeof(struct sockaddr_in6)) {
        struct sockaddr_in6 a;
        memcpy(&a, addr, sizeof(a));
        if (IN6_IS_ADDR_UNSPECIFIED(&a.sin6_addr)) {
            int v6only = 0;
            socklen_t vl = sizeof(v6only);
            getsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &v6only, &vl);
            if (v6only) {
                a.sin6_addr = in6addr_loopback;
            } else {
                static const unsigned char mapped[16] =
                    {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 127, 0, 0, 1};
                memcpy(&a.sin6_addr, mapped, 16);
            }
            return real_bind(fd, (const struct sockaddr *)&a, sizeof(a));
        }
    }
    return real_bind(fd, addr, len);
}
