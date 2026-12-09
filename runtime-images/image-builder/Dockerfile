# SPDX-License-Identifier: Apache-2.0
# image-builder — l'outil de CONSTRUCTION d'image de runtime par le locataire (ADR 0097, 2026-10-27).
#
# Le conteneur de poussée du Job de construction (`runtime-build.yaml.ftl` de graal-api) : il archive la couche
# de dépendances installée par l'init-container (dans l'image de base elle-même), l'ajoute à la base par
# `crane append` et pousse vers le dépôt du locataire. Ni démon, ni root, ni privilège, ni user namespace :
# go-containerregistry écrit le registre en HTTP, il ne monte rien. C'est ce qui le rend admissible en PSA
# `restricted`, là où kaniko (root) et BuildKit rootless (seccomp/AppArmor `unconfined`) ne le sont pas.
#
# = la toolbox de la plateforme (bash, jq, tar de BusyBox, tini, curl, uid 10001) + le binaire `crane`, copié
# depuis son image officielle épinglée par digest (aucun téléchargement à la main, aucun RUN réseau : l'image se
# construit hors ligne). RUNTIME_REGISTRY : le registre où l'exploitant publie les images de runtime (celui
# que le chart dérive de global.imageRegistry, suivi de graal-runtime) ; sa CI le passe en --build-arg.
ARG RUNTIME_REGISTRY=registry.example.com/graal-runtime
ARG CRANE_IMAGE=gcr.io/go-containerregistry/crane:v0.22.1@sha256:1f968817b95790bed063f71175aa6b8ff879fa17064020415f3e18bb6e6a36e1
ARG BASE_IMAGE=${RUNTIME_REGISTRY}/toolbox:89ed1ab7d4eba34cbf7b100630f31bb0145d72c1@sha256:219f1079eec4c28742be570ed047317f5581ecea9175af8f36b69c424112c047

FROM ${CRANE_IMAGE} AS crane

FROM ${BASE_IMAGE}
# Pas d'apostrophe dans les LABEL : kaniko la lit comme une quote ouvrante, même entre guillemets doubles
# (« unexpected end of statement while looking for matching single-quote », build du 2026-10-28).
LABEL org.opencontainers.image.title="graal image-builder" \
      org.opencontainers.image.description="Construction des images de runtime sans root (toolbox + crane)" \
      org.opencontainers.image.version="crane-0.22.1"
# Propriété root, mode de l'image officielle (0755) : l'uid 10001 l'exécute, ne le remplace pas. Pas de
# --chmod : il exige BuildKit, et la CI (kaniko) comme le constructeur classique doivent passer.
COPY --from=crane /ko-app/crane /usr/local/bin/crane
# Le binaire est statique (Go) : il tourne sur musl. Vérifié au build, sans réseau.
RUN crane version
ENV HOME=/home/graal
WORKDIR /home/graal
USER 10001:10001
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/bin/bash"]
