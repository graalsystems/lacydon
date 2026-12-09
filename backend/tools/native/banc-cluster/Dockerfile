# SPDX-License-Identifier: Apache-2.0
# Image de BANC du binaire natif (jamais poussée) : le binaire et ses bibliothèques, uid 10001, rootfs figé côté pod.
FROM debian:trixie
COPY native/ /app/
USER 10001:10001
ENV GRAAL_MANAGEMENT_PORT=8081
EXPOSE 8080 8081
ENTRYPOINT ["/app/graal-api"]
