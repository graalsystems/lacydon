<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Prélude commun des entraînements distribués (ADR 0048 ; DistributedTrainingMode) : un Job indexé
     de `pods` pods, l'index de CE pod dans JOB_COMPLETION_INDEX (posé par le contrôleur de Job), et un
     Service headless qui donne à chaque pod le nom <clé>-job-<index>.r-<clé>.<ns>.svc. Aucun appel à
     l'apiserver : le rendez-vous passe par ces noms. Les valeurs calculées par membre (index, rang)
     le sont ICI, dans le shell, jamais dans `env` (fiche orchestrateur-runs.md §2.6). -->
<#assign d = distributed>
export GRAAL_FRAMEWORK=${d.framework}
export GRAAL_PODS=${d.pods?c}
export GRAAL_WORKERS=${d.workers?c}
export GRAAL_INDEX="${r"${JOB_COMPLETION_INDEX:-0}"}"
export GRAAL_COORDINATOR=${d.coordinator}
export GRAAL_PORT=${d.port?c}
export GRAAL_PEERS=<#list d.peers as peer>${peer}<#sep>,</#sep></#list>
export GRAAL_CPUS=${d.cpus?c}
export GRAAL_MEMORY_MB=${d.memoryMb?c}
<#-- Les bibliothèques numériques liraient sinon les cœurs du NŒUD, pas la limite du conteneur. -->
export OMP_NUM_THREADS=$GRAAL_CPUS
export MKL_NUM_THREADS=$GRAAL_CPUS
# Attend que des noms du run se résolvent (le Service headless publie les pods avant qu'ils soient prêts).
graal_wait_dns() {
  python3 - "$@" <<'GRAAL_WAIT_DNS'
import socket, sys, time
deadline = time.time() + 600
for host in sys.argv[1:]:
    while True:
        try:
            socket.getaddrinfo(host, None)
            break
        except OSError:
            if time.time() > deadline:
                print(f"rendez-vous : {host} introuvable après 600 s", file=sys.stderr, flush=True)
                sys.exit(3)
            time.sleep(2)
print("rendez-vous : " + " ".join(sys.argv[1:]) + " résolu(s)", flush=True)
GRAAL_WAIT_DNS
}
# Attend qu'un port du run accepte les connexions (tracker, scheduler).
graal_wait_tcp() {
  python3 - "$1" "$2" <<'GRAAL_WAIT_TCP'
import socket, sys, time
host, port, deadline = sys.argv[1], int(sys.argv[2]), time.time() + 600
while True:
    try:
        socket.create_connection((host, port), timeout=5).close()
        break
    except OSError:
        if time.time() > deadline:
            print(f"rendez-vous : {host}:{port} injoignable après 600 s", file=sys.stderr, flush=True)
            sys.exit(3)
        time.sleep(2)
print(f"rendez-vous : {host}:{port} joignable", flush=True)
GRAAL_WAIT_TCP
}
# L'adresse IP d'un nom du run (ps-lite lie son scheduler à une IP, pas à un nom).
graal_resolve() {
  python3 -c 'import socket, sys; print(socket.gethostbyname(sys.argv[1]))' "$1"
}
echo "$GRAAL_FRAMEWORK distribué : pod $GRAAL_INDEX sur $GRAAL_PODS, $GRAAL_CPUS CPU, $GRAAL_MEMORY_MB Mio, coordinateur $GRAAL_COORDINATOR:$GRAAL_PORT"
