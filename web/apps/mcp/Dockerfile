# SPDX-License-Identifier: Apache-2.0
# Image du serveur MCP graal : UN fichier JavaScript exécuté par Node, sans shell, sans gestionnaire
# de paquets, sans node_modules, sous un utilisateur non-root à UID fixe.
#
# Contexte de build attendu : web/apps/mcp, avec dist/ déjà produit par la forme autonome du build
# (tout est inliné, licences des paquets tiers comprises) :
#
#   pnpm -C web/apps/mcp build:standalone
#   docker build -t graal-mcp:dev web/apps/mcp
#   docker run --rm --read-only --cap-drop ALL --security-opt no-new-privileges -p 17332:7332 \
#     -e GRAAL_MCP_ALLOWED_HOSTS=localhost,127.0.0.1 \
#     -e GRAAL_MCP_TENANTS='[{"tenant":"energie-demo","realm":"energie-demo","clientId":"agent-mcp"}]' \
#     graal-mcp:dev
#
# Épinglé PAR DIGEST comme les autres Dockerfile du dépôt : deux constructions du même commit donnent
# la même image. Distroless « nonroot » : ni /bin/sh, ni apt, ni npm ; Node 24 et ses bibliothèques.
# Pour monter de version : `crane digest gcr.io/distroless/nodejs24-debian13:nonroot`.
# Debian 13 depuis le 2026-10-15 : nodejs24-debian12 n'était plus reconstruite (même digest, libssl3
# 3.0.18, CVE-2026-31789 CRITICAL et cinq HIGH corrigés en 3.0.19/3.0.20) ; debian13 : 0 CRITICAL/HIGH.
FROM gcr.io/distroless/nodejs24-debian13:nonroot@sha256:59c479c9b8c123e66047315c968aa2d35e31ae5149c856e4110a79c8b3563f0b

# UID:GID NUMÉRIQUES et fixes (65532 = « nonroot » de distroless) : `runAsNonRoot` de Kubernetes ne
# sait vérifier qu'un utilisateur numérique. Aucune capacité, aucun fichier inscriptible n'est requis :
# l'image tient sous PSA « restricted » (runAsNonRoot, allowPrivilegeEscalation: false,
# capabilities.drop: [ALL], seccompProfile RuntimeDefault) et sur un rootfs en lecture seule.
#
# Le code et son répertoire appartiennent à root, le fichier n'est que lisible : même sur un rootfs
# inscriptible, le processus ne peut ni réécrire ni remplacer ce qu'il exécute. Trois pièges
# mesurés le 2026-09-27 : l'image de base est DÉJÀ en `USER 65532`, donc un WORKDIR hérite de cet
# utilisateur et /app lui appartient (il pourrait renommer le fichier) ; un `COPY --chmod=0444` qui
# crée lui-même /app lui donne aussi 0444, et Node ne peut plus y entrer (MODULE_NOT_FOUND). D'où
# `USER 0:0` le temps de créer /app et d'y copier, puis retour à 65532.
USER 0:0
WORKDIR /app
COPY --chown=0:0 --chmod=0444 dist/graal-mcp.standalone.mjs /app/graal-mcp.mjs
COPY --chown=0:0 --chmod=0444 dist/graal-mcp.standalone.licenses.txt /app/THIRD-PARTY-LICENSES.txt
USER 65532:65532

# Dans un conteneur, on écoute sur toutes les interfaces — donc JAMAIS avec les identifiants du
# serveur : le jeton de l'appelant est exigé (GRAAL_MCP_REQUIRE_BEARER=1). Les noms admis dans
# l'en-tête Host (GRAAL_MCP_ALLOWED_HOSTS, ex. mcp.<domaine>) sont propres à chaque installation et
# n'ont pas de défaut ici : sans eux, le serveur REFUSE de démarrer (garde contre le DNS rebinding).
ENV NODE_ENV=production \
    GRAAL_MCP_HOST=0.0.0.0 \
    GRAAL_MCP_PORT=7332 \
    GRAAL_MCP_REQUIRE_BEARER=1

EXPOSE 7332

# Pas de shell pour un `wget` : la sonde est écrite en Node. `/healthz` ne dit rien de la
# configuration et échappe à la garde Host (les sondes de Kubernetes visent l'IP du pod).
HEALTHCHECK --interval=30s --timeout=3s CMD ["/nodejs/bin/node", "-e", "fetch('http://127.0.0.1:' + (process.env.GRAAL_MCP_PORT || 7332) + '/healthz').then((r) => process.exit(r.ok ? 0 : 1), () => process.exit(1))"]

ENTRYPOINT ["/nodejs/bin/node", "/app/graal-mcp.mjs"]
CMD ["--http"]
