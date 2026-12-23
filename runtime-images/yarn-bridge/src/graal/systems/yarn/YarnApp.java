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
 * The IN-MEMORY state of a YARN application in distributed mode (ADR 0054, phase 2): what the
 * emulated ResourceManager knows about it. A restart of the bridge makes the running applications fail (like a
 * ResourceManager without a state store); graal keeps the run, which ends in failure.
 *
 * <p>Each YARN container is a POD of the run (one emulated NodeManager, {@link NodeManagerShim}, per pod): the
 * {@code am} pod (the main pod of the run) carries the ApplicationMaster; the {@code c<N>} pods are created by
 * graal-api at the request of the emulated scheduler, one per requested container.</p>
 */
final class YarnApp {

    /** A registered emulated NodeManager: a pod of the run. */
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

    /** The shape of a container request: priority and capability. */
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
    /** The slots requested from graal-api and not yet registered, with the shape they were requested for. */
    final Map<String, Ask> pendingSlots = new ConcurrentHashMap<>();
    /** The shape each slot (pod) was requested for. */
    final Map<String, Ask> slotAsk = new ConcurrentHashMap<>();
    /** The pending requests, "*" only (locality is meaningless: one pod per container). */
    final Map<Ask, Integer> asks = new LinkedHashMap<>();
    final List<ContainerStatus> completed = new ArrayList<>();
    final Map<ContainerId, Node> containerNodes = new ConcurrentHashMap<>();

    volatile boolean amLaunched;
    volatile boolean amRegistered;
    /** Reread after a restart of the bridge: the ApplicationMaster must re-register and request its containers again. */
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
