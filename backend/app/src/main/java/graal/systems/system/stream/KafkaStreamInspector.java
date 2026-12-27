package graal.systems.system.stream;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.reactive.Blocking;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.StreamInspection;
import graal.systems.system.adapter.StreamInspectorAdapter;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * Reads a Kafka READ-ONLY: a consumer WITHOUT a group ({@code assign} + {@code seek}, never {@code subscribe}),
 * without offset commits ({@code enable.auto.commit=false}), so nothing is created or moved on the broker.
 * Connection bounded to 5 s, read to 10 s. Every broker it dials goes through the resolver of the endpoint
 * ({@link GuardedKafkaConsumer}).
 */
@Slf4j
public class KafkaStreamInspector implements StreamInspectorAdapter {

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    /** Beyond that, we stop reading: a topic with thousands of partitions is not a preview. */
    static final int MAX_PARTITIONS_READ = 32;

    @Override
    public boolean supports(String engine) {
        return KAFKA.equals(engine);
    }

    @Override
    public Mono<StreamInspection> inspect(Endpoint endpoint, String topic, int limit) {
        return Blocking.call(() -> inspectBlocking(endpoint, topic, limit))
                .onErrorMap(e -> !(e instanceof graal.systems.core.InternalException), e -> {
                    log.info("Inspection Kafka impossible ({})", e.getClass().getSimpleName());
                    return StandardErrorCodes.STREAM_UNAVAILABLE.badGateway(String.join(",", endpoint.bootstrap()),
                            e instanceof TimeoutException ? "timeout" : e.getClass().getSimpleName());
                });
    }

    StreamInspection inspectBlocking(Endpoint endpoint, String topic, int limit) {
        long start = System.nanoTime();
        try (Consumer<byte[], byte[]> consumer = GuardedKafkaConsumer.open(properties(endpoint), endpoint.resolver())) {
            StreamInspection out = new StreamInspection();
            out.setEngine(KAFKA);
            if (topic == null) {
                listTopics(consumer, out);
            } else {
                readTopic(consumer, topic, limit, out);
            }
            out.setElapsedMs((System.nanoTime() - start) / 1_000_000);
            return out;
        }
    }

    static Properties properties(Endpoint endpoint) {
        Properties p = new Properties();
        if (endpoint.clientProps() != null) {
            p.putAll(endpoint.clientProps());
        }
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, String.join(",", endpoint.bootstrap()));
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        // No group, no committed offset, no topic creation: we look, we do not touch.
        p.remove(ConsumerConfig.GROUP_ID_CONFIG);
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, "false");
        p.put(ConsumerConfig.CLIENT_ID_CONFIG, "graal-inspect");
        p.put(ConsumerConfig.SOCKET_CONNECTION_SETUP_TIMEOUT_MS_CONFIG, String.valueOf(CONNECT_TIMEOUT.toMillis()));
        p.put(ConsumerConfig.SOCKET_CONNECTION_SETUP_TIMEOUT_MAX_MS_CONFIG, String.valueOf(CONNECT_TIMEOUT.toMillis()));
        p.put(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, String.valueOf(READ_TIMEOUT.toMillis()));
        p.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, String.valueOf(READ_TIMEOUT.toMillis()));
        p.put(ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG, String.valueOf(StreamInspection.MAX_TOTAL_BYTES));
        p.put(ConsumerConfig.FETCH_MAX_BYTES_CONFIG, String.valueOf(4 * StreamInspection.MAX_TOTAL_BYTES));
        return p;
    }

    private void listTopics(Consumer<byte[], byte[]> consumer, StreamInspection out) {
        Map<String, List<PartitionInfo>> topics = new TreeMap<>(consumer.listTopics(READ_TIMEOUT));
        for (Map.Entry<String, List<PartitionInfo>> e : topics.entrySet()) {
            // Internal topics (__consumer_offsets, __transaction_state) are not the user's.
            if (e.getKey().startsWith("__")) {
                continue;
            }
            if (out.getTopics().size() >= StreamInspection.MAX_TOPICS) {
                out.setTruncated(true);
                break;
            }
            out.getTopics().add(new StreamInspection.Topic(e.getKey(), e.getValue() == null ? null : e.getValue().size()));
        }
    }

    private void readTopic(Consumer<byte[], byte[]> consumer, String topic, int limit, StreamInspection out) {
        out.setTopic(topic);
        List<PartitionInfo> infos = consumer.partitionsFor(topic, READ_TIMEOUT);
        if (infos == null || infos.isEmpty()) {
            throw StandardErrorCodes.STREAM_INVALID.wrapAsException("unknown topic " + topic);
        }
        List<TopicPartition> all = infos.stream().map(i -> new TopicPartition(i.topic(), i.partition()))
                .sorted(Comparator.comparingInt(TopicPartition::partition)).toList();
        Map<TopicPartition, Long> begin = consumer.beginningOffsets(all, READ_TIMEOUT);
        Map<TopicPartition, Long> end = consumer.endOffsets(all, READ_TIMEOUT);
        for (TopicPartition tp : all) {
            long b = begin.getOrDefault(tp, 0L);
            long e = end.getOrDefault(tp, 0L);
            out.getPartitions().add(new StreamInspection.PartitionInfo(tp.partition(), b, e, Math.max(0, e - b)));
        }
        List<TopicPartition> read = new ArrayList<>();
        Map<TopicPartition, Long> from = new HashMap<>();
        for (TopicPartition tp : all) {
            if (read.size() >= MAX_PARTITIONS_READ) {
                out.setTruncated(true);
                break;
            }
            long b = begin.getOrDefault(tp, 0L);
            long e = end.getOrDefault(tp, 0L);
            if (e > b) {
                read.add(tp);
                from.put(tp, Math.max(b, e - limit));
            }
        }
        if (read.isEmpty()) {
            return;
        }
        consumer.assign(read);
        for (TopicPartition tp : read) {
            consumer.seek(tp, from.get(tp));
        }
        List<StreamInspection.Message> messages = new ArrayList<>();
        long deadline = System.nanoTime() + READ_TIMEOUT.toNanos();
        Map<TopicPartition, Boolean> done = new HashMap<>();
        while (done.size() < read.size() && System.nanoTime() < deadline) {
            ConsumerRecords<byte[], byte[]> records = consumer.poll(Duration.ofMillis(500));
            for (ConsumerRecord<byte[], byte[]> r : records) {
                TopicPartition tp = new TopicPartition(r.topic(), r.partition());
                if (r.offset() < end.get(tp)) {
                    messages.add(message(r));
                }
            }
            for (TopicPartition tp : read) {
                if (consumer.position(tp, READ_TIMEOUT) >= end.get(tp)) {
                    done.put(tp, Boolean.TRUE);
                }
            }
        }
        if (done.size() < read.size()) {
            out.setTruncated(true);
        }
        // Most recent first; on a tie, the largest partition then offset.
        messages.sort(Comparator.comparing(StreamInspection.Message::getTimestamp, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(StreamInspection.Message::getOffset, Comparator.nullsFirst(Comparator.naturalOrder()))
                .reversed());
        if (messages.size() > limit) {
            messages = messages.subList(0, limit);
            out.setTruncated(true);
        }
        long total = 0;
        for (StreamInspection.Message m : messages) {
            long size = (m.getValue() == null ? 0 : m.getValue().length()) + (m.getKey() == null ? 0 : m.getKey().length());
            if (total + size > StreamInspection.MAX_TOTAL_BYTES) {
                out.setTruncated(true);
                break;
            }
            total += size;
            out.getMessages().add(m);
        }
    }

    static StreamInspection.Message message(ConsumerRecord<byte[], byte[]> r) {
        StreamInspection.Message m = new StreamInspection.Message();
        m.setId(r.partition() + ":" + r.offset());
        m.setPartition(r.partition());
        m.setOffset(r.offset());
        if (r.timestamp() >= 0) {
            m.setTimestamp(Instant.ofEpochMilli(r.timestamp()));
        }
        m.setKey(Text.of(r.key(), StreamInspection.MAX_VALUE_BYTES));
        byte[] value = r.value();
        m.setValueSize(value == null ? null : (long) value.length);
        if (value != null) {
            m.setValue(Text.of(value, StreamInspection.MAX_VALUE_BYTES));
            m.setValueTruncated(value.length > StreamInspection.MAX_VALUE_BYTES);
        }
        // Headers are not returned: they sometimes carry tokens or credentials.
        return m;
    }
}
