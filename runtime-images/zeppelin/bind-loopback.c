/*
 * bind-loopback.c — préchargé (LD_PRELOAD) dans les processus de l'image zeppelin.
 *
 * Pourquoi : Zeppelin 0.12.1 crée ses serveurs Thrift par `new TServerSocket(port)`, SANS
 * adresse (RemoteInterpreterEventServer côté serveur, RemoteInterpreterServer dans chaque
 * processus d'interpréteur) : ils écoutent sur toutes les interfaces, et AUCUNE option de
 * configuration ne change cette adresse (lu dans le bytecode 0.12.1 le 2026-09-28 ;
 * ZEPPELIN_LOCAL_IP ne règle que l'adresse ANNONCÉE). En mode local tout tient dans le
 * conteneur : seule la boucle locale est utile.
 *
 * Ce que fait la bibliothèque : un bind() TCP (SOCK_STREAM) sur l'adresse « quelconque »
 * (0.0.0.0, ou :: pour une socket IPv6) est réécrit vers la boucle locale (127.0.0.1, ou
 * ::ffff:127.0.0.1 pour une socket IPv6 double pile, ce qu'ouvre la JVM ; ::1 si la socket
 * est IPv6 seule). Tout autre bind() (adresse explicite, UDP, socket UNIX) passe tel quel.
 * GRAAL_BIND_LOOPBACK=0 désactive la réécriture (diagnostic).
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
