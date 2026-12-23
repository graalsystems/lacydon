<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Common prelude of distributed trainings (ADR 0048; DistributedTrainingMode): an indexed Job
     of `pods` pods, the index of THIS pod in JOB_COMPLETION_INDEX (set by the Job controller), and a
     headless Service that gives each pod the name <key>-job-<index>.r-<key>.<ns>.svc. No call to the
     apiserver: the rendezvous goes through these names. Values computed per member (index, rank)
     are computed HERE, in the shell, never in `env` (record run-orchestrator.md §2.6). -->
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
<#-- Otherwise the numerical libraries would read the NODE's cores, not the container's limit. -->
export OMP_NUM_THREADS=$GRAAL_CPUS
export MKL_NUM_THREADS=$GRAAL_CPUS
# Waits for names of the run to resolve (the headless Service publishes pods before they are ready).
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
                print(f"rendezvous: {host} not found after 600 s", file=sys.stderr, flush=True)
                sys.exit(3)
            time.sleep(2)
print("rendezvous: " + " ".join(sys.argv[1:]) + " resolved", flush=True)
GRAAL_WAIT_DNS
}
# Waits for a port of the run to accept connections (tracker, scheduler).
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
            print(f"rendezvous: {host}:{port} unreachable after 600 s", file=sys.stderr, flush=True)
            sys.exit(3)
        time.sleep(2)
print(f"rendezvous: {host}:{port} reachable", flush=True)
GRAAL_WAIT_TCP
}
# The IP address of a name of the run (ps-lite binds its scheduler to an IP, not to a name).
graal_resolve() {
  python3 -c 'import socket, sys; print(socket.gethostbyname(sys.argv[1]))' "$1"
}
echo "$GRAAL_FRAMEWORK distributed: pod $GRAAL_INDEX of $GRAAL_PODS, $GRAAL_CPUS CPU, $GRAAL_MEMORY_MB MiB, coordinator $GRAAL_COORDINATOR:$GRAAL_PORT"
