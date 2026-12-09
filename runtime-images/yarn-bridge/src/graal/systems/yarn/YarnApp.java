// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import org.apache.hadoop.yarn.api.records.ApplicationAttemptId;
import org.apache.hadoop.yarn.api.records.ApplicationId;
import org.apache.hadoop.yarn.api.records.ApplicationSubmissionContext;
import org.apache.hadoop.yarn.api.records.ContainerId;
import org.apache.hadoop.yarn.api.records.ContainerStatus;
import org.apache.hadoop.yarn.api.records.FinalApplicationStatus;
import org.apache.hadoop.yarn.api.records.NodeId;
import org.apache.hadoop.yarn.api.records.Resource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * L'état, EN MÉMOIRE, d'une application YARN en mode réparti (ADR 0054, phase 2) : ce que le
 * ResourceManager émulé sait d'elle. Un redémarrage du pont fait échouer les applications en cours (comme un
 * ResourceManager sans magasin d'état) ; graal garde le run, qui finit en échec.
 *
 * <p>Chaque conteneur YARN est un POD du run (un NodeManager émulé, {@link NodeManagerShim}, par pod) : le pod
 * {@code am} (le pod principal du run) porte l'ApplicationMaster ; les pods {@code c<N>} sont créés par
 * graal-api à la demande de l'ordonnanceur émulé, un par conteneur demandé.</p>
 */
final class YarnApp {

    /** Un NodeManager émulé enregistré : un pod du run. */
    static final class Node {
        final String slot;
        final String host;
        final int port;
        final int memoryMb;
        final int vcores;
        volatile ContainerId container;
        volatile boolean exitRequested;
        volatile boolean containerDone;
        volatile long lastSeen = System.currentTimeMillis();

        Node(String slot, String host, int port, int memoryMb, int vcores) {
            this.slot = slot;
            this.host = host;
            this.port = port;
            this.memoryMb = memoryMb;
            this.vcores = vcores;
        }

        NodeId nodeId() {
            return NodeId.newInstance(this.host, this.port);
        }
    }

    /** La forme d'une demande de conteneur : priorité et capacité. */
    static final class Ask {
        final int priority;
        final long memoryMb;
        final int vcores;

        Ask(int priority, long memoryMb, int vcores) {
            this.priority = priority;
            this.memoryMb = memoryMb;
            this.vcores = vcores;
        }

        Resource resource() {
            return Resource.newInstance(this.memoryMb, this.vcores);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Ask)) {
                return false;
            }
            Ask a = (Ask) o;
            return a.priority == this.priority && a.memoryMb == this.memoryMb && a.vcores == this.vcores;
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.priority, this.memoryMb, this.vcores);
        }

        @Override
        public String toString() {
            return "p" + this.priority + "/" + this.memoryMb + "MB/" + this.vcores + "vc";
        }
    }

    final ApplicationId id;
    final ApplicationAttemptId attempt;
    final ApplicationSubmissionContext context;
    final String callerToken;
    final String user;
    final long submitTime;
    final AtomicLong containerSequence = new AtomicLong(1);
    final AtomicInteger slotSequence = new AtomicInteger();
    final AtomicInteger responseId = new AtomicInteger();

    final Map<String, Node> nodes = new ConcurrentHashMap<>();
    /** Les slots demandés à graal-api et pas encore enregistrés, avec la forme pour laquelle ils l'ont été. */
    final Map<String, Ask> pendingSlots = new ConcurrentHashMap<>();
    /** La forme pour laquelle chaque slot (pod) a été demandé. */
    final Map<String, Ask> slotAsk = new ConcurrentHashMap<>();
    /** Les demandes en cours, « * » seulement (la localité n'a pas de sens : un pod par conteneur). */
    final Map<Ask, Integer> asks = new LinkedHashMap<>();
    final List<ContainerStatus> completed = new ArrayList<>();
    final Map<ContainerId, Node> containerNodes = new ConcurrentHashMap<>();

    volatile boolean amLaunched;
    volatile boolean amRegistered;
    /** Relue après un redémarrage du pont : l'ApplicationMaster doit se réenregistrer et redemander ses conteneurs. */
    volatile boolean resync;
    volatile boolean finished;
    volatile FinalApplicationStatus finalStatus = FinalApplicationStatus.UNDEFINED;
    volatile String diagnostics = "";
    volatile String trackingUrl = "";

    YarnApp(ApplicationId id, ApplicationSubmissionContext context, String callerToken, String user) {
        this(id, context, callerToken, user, System.currentTimeMillis());
    }

    YarnApp(ApplicationId id, ApplicationSubmissionContext context, String callerToken, String user, long submitTime) {
        this.submitTime = submitTime;
        this.id = id;
        this.attempt = ApplicationAttemptId.newInstance(id, 1);
        this.context = context;
        this.callerToken = callerToken;
        this.user = user;
    }

    ContainerId nextContainerId() {
        return ContainerId.newContainerId(this.attempt, this.containerSequence.getAndIncrement());
    }
}
