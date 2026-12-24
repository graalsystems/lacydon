# SPDX-License-Identifier: Apache-2.0
# TEST BENCH image of the native binary (never pushed): the binary and its libraries, uid 10001, rootfs frozen
# on the pod side.
FROM debian:trixie
COPY native/ /app/
USER 10001:10001
ENV GRAAL_MANAGEMENT_PORT=8081
EXPOSE 8080 8081
ENTRYPOINT ["/app/graal-api"]
