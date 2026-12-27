package graal.systems.system.stream;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.StreamInspection;
import graal.systems.system.adapter.StreamInspectorAdapter.Endpoint;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.message.ApiVersionsResponseData;
import org.apache.kafka.common.message.ListOffsetsResponseData;
import org.apache.kafka.common.message.MetadataResponseData;
import org.apache.kafka.common.message.ResponseHeaderData;
import org.apache.kafka.common.protocol.ApiKeys;
import org.apache.kafka.common.protocol.ApiMessage;
import org.apache.kafka.common.requests.RequestHeader;
import org.apache.kafka.common.requests.RequestUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A Kafka client reads from the brokers the cluster ANNOUNCES. A cluster that announces an address graal-api must not
 * reach is not followed there. The library has no setting for this ({@link GuardedKafkaConsumer} uses its internal
 * classes): these tests are what a new version of it has to pass.
 */
class KafkaAnnouncedBrokersTest {

    private static final InetAddress HERE = address();
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final String TOPIC = "orders";

    @Test
    @DisplayName("announced at an address the rule allows, by address or by name: read there")
    void allowed() throws Exception {
        try (Broker first = new Broker(HERE); Broker leader = new Broker(HERE)) {
            for (String host : List.of(HERE.getHostAddress(), "node.example")) {
                first.announces(host, leader.port());
                leader.announces(host, leader.port());
                int before = leader.clients();
                StreamInspection read = inspect(first, name -> name.equals("node.example") ? new InetAddress[]{HERE} : InetAddress.getAllByName(name));
                assertThat(read.getPartitions()).as(host).hasSize(1);
                assertThat(leader.clients()).as(host).isGreaterThan(before);
            }
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("announced at an internal address, by address or by name: never dialed, 502")
    void internal() throws Exception {
        try (Broker first = new Broker(HERE); Broker internal = new Broker(LOOPBACK)) {
            for (String host : List.of("127.0.0.1", "node.example")) {
                first.announces(host, internal.port());
                assertThatThrownBy(() -> inspect(first, name -> name.equals("node.example") ? new InetAddress[]{LOOPBACK} : InetAddress.getAllByName(name)))
                        .as(host).isInstanceOfSatisfying(InternalException.class,
                                e -> assertThat(e.getError().getCode()).isEqualTo("STREAM_UNAVAILABLE"));
                assertThat(internal.clients()).as(host).isZero();
            }
            // What makes the test worth something: the library's own consumer does go there.
            first.announces("127.0.0.1", internal.port());
            try (KafkaConsumer<byte[], byte[]> plain = new KafkaConsumer<>(KafkaStreamInspector.properties(endpoint(first, InetAddress::getAllByName)))) {
                assertThatThrownBy(() -> plain.endOffsets(List.of(new TopicPartition(TOPIC, 0)), Duration.ofSeconds(3)));
            } catch (AssertionError e) {
                // It even got an answer.
            }
            assertThat(internal.clients()).isPositive();
        }
    }

    private static StreamInspection inspect(Broker broker, DestinationPolicy.Resolver names) {
        DestinationPolicy policy = DestinationPolicy.of(HERE.getHostAddress() + "/32");
        return new KafkaStreamInspector().inspect(endpoint(broker, host -> policy.addresses(host, names)), TOPIC, 5).block();
    }

    private static Endpoint endpoint(Broker broker, DestinationPolicy.Resolver resolver) {
        return new Endpoint("kafka", List.of(HERE.getHostAddress() + ":" + broker.port()), null, Map.of(), resolver);
    }

    /** A broker reduced to what a reader asks of an empty topic: which versions, who leads the partition, which offsets. */
    private static final class Broker implements AutoCloseable {

        private final ServerSocket socket;
        private final AtomicInteger clients = new AtomicInteger();
        private volatile String host;
        private volatile int port;

        Broker(InetAddress address) throws IOException {
            this.socket = new ServerSocket(0, 50, address);
            announces(address.getHostAddress(), port());
            Thread.ofPlatform().daemon().start(() -> {
                while (!this.socket.isClosed()) {
                    try {
                        Socket client = this.socket.accept();
                        this.clients.incrementAndGet();
                        Thread.ofVirtual().start(() -> serve(client));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        /** The only broker of the cluster, leader of its only partition. */
        void announces(String host, int port) {
            this.host = host;
            this.port = port;
        }

        int port() {
            return this.socket.getLocalPort();
        }

        int clients() {
            return this.clients.get();
        }

        private void serve(Socket client) {
            try (client; DataInputStream in = new DataInputStream(client.getInputStream()); DataOutputStream out = new DataOutputStream(client.getOutputStream())) {
                while (true) {
                    byte[] request = new byte[in.readInt()];
                    in.readFully(request);
                    RequestHeader header = RequestHeader.parse(ByteBuffer.wrap(request));
                    ByteBuffer response = RequestUtils.serialize(new ResponseHeaderData().setCorrelationId(header.correlationId()),
                            header.apiKey().responseHeaderVersion(header.apiVersion()), answer(header.apiKey()), header.apiVersion());
                    out.writeInt(response.remaining());
                    out.write(response.array(), response.arrayOffset() + response.position(), response.remaining());
                    out.flush();
                }
            } catch (Exception e) {
                // The client hung up, or asked for something else: what is asserted is who came.
            }
        }

        private ApiMessage answer(ApiKeys asked) {
            return switch (asked) {
                case API_VERSIONS -> {
                    ApiVersionsResponseData.ApiVersionCollection versions = new ApiVersionsResponseData.ApiVersionCollection();
                    for (ApiKeys key : List.of(ApiKeys.API_VERSIONS, ApiKeys.METADATA, ApiKeys.LIST_OFFSETS, ApiKeys.FETCH)) {
                        versions.add(new ApiVersionsResponseData.ApiVersion().setApiKey(key.id).setMinVersion(key.oldestVersion())
                                .setMaxVersion(key.latestVersion()));
                    }
                    yield new ApiVersionsResponseData().setApiKeys(versions);
                }
                case METADATA -> {
                    MetadataResponseData.MetadataResponseBrokerCollection brokers = new MetadataResponseData.MetadataResponseBrokerCollection();
                    brokers.add(new MetadataResponseData.MetadataResponseBroker().setNodeId(1).setHost(this.host).setPort(this.port));
                    MetadataResponseData.MetadataResponseTopicCollection topics = new MetadataResponseData.MetadataResponseTopicCollection();
                    topics.add(new MetadataResponseData.MetadataResponseTopic().setName(TOPIC).setTopicId(new Uuid(1, 1)).setPartitions(List.of(
                            new MetadataResponseData.MetadataResponsePartition().setPartitionIndex(0).setLeaderId(1)
                                    .setReplicaNodes(List.of(1)).setIsrNodes(List.of(1)))));
                    yield new MetadataResponseData().setClusterId("test").setControllerId(1).setBrokers(brokers).setTopics(topics);
                }
                case LIST_OFFSETS -> new ListOffsetsResponseData().setTopics(List.of(
                        new ListOffsetsResponseData.ListOffsetsTopicResponse().setName(TOPIC).setPartitions(List.of(
                                new ListOffsetsResponseData.ListOffsetsPartitionResponse().setPartitionIndex(0).setOffset(0)))));
                default -> throw new IllegalStateException("not played: " + asked);
            };
        }

        @Override
        public void close() throws IOException {
            this.socket.close();
        }
    }

    /** A non-loopback private address of this machine, which the operator's exception can open. */
    private static InetAddress address() {
        try {
            return NetworkInterface.networkInterfaces().flatMap(NetworkInterface::inetAddresses)
                    .filter(a -> a instanceof Inet4Address && a.isSiteLocalAddress()).findFirst()
                    .orElseGet(() -> Assumptions.abort("no private IPv4 address on this machine"));
        } catch (SocketException e) {
            throw new IllegalStateException(e);
        }
    }
}
