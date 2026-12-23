package graal.systems.system.stream;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.StreamInspection;
import graal.systems.system.adapter.StreamInspectorAdapter;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a Pulsar through its ADMINISTRATION API (HTTP): list of topics, internal statistics, and
 * {@code examinemessage}, which reads a message WITHOUT a subscription or a cursor. Nothing is created on the
 * broker.
 * Connection bounded to 5 s, read to 10 s in total.
 */
@Slf4j
public class PulsarStreamInspector implements StreamInspectorAdapter {

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    static final int MAX_NAMESPACES = 20;
    static final int MAX_PARTITIONS_READ = 16;

    private static final Pattern PARTITION = Pattern.compile("^(.*)-partition-(\\d+)$");
    /** {@code persistent://tenant/namespace/name} or the name alone (tenant {@code public}, namespace {@code default}). */
    private static final Pattern FULL = Pattern.compile("^persistent://([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.%-]+)$");
    private static final Pattern SHORT = Pattern.compile("^[A-Za-z0-9_.%-]+$");

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @Override
    public boolean supports(String engine) {
        return PULSAR.equals(engine);
    }

    @Override
    public Mono<StreamInspection> inspect(Endpoint endpoint, String topic, int limit) {
        return Blocking.call(() -> inspectBlocking(endpoint, topic, limit))
                .onErrorMap(e -> !(e instanceof graal.systems.core.InternalException), e -> {
                    log.info("Inspection Pulsar impossible ({})", e.getClass().getSimpleName());
                    return StandardErrorCodes.STREAM_UNAVAILABLE.badGateway(endpoint.adminUrl(),
                            e instanceof java.net.http.HttpTimeoutException ? "timeout" : e.getClass().getSimpleName());
                });
    }

    StreamInspection inspectBlocking(Endpoint endpoint, String topic, int limit) throws IOException, InterruptedException {
        long start = System.nanoTime();
        long deadline = start + READ_TIMEOUT.toNanos();
        StreamInspection out = new StreamInspection();
        out.setEngine(PULSAR);
        String base = endpoint.adminUrl().replaceAll("/+$", "");
        if (topic == null) {
            listTopics(base, deadline, out);
        } else {
            readTopic(base, topic, limit, deadline, out);
        }
        out.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return out;
    }

    private void listTopics(String base, long deadline, StreamInspection out) throws IOException, InterruptedException {
        TreeMap<String, Integer> topics = new TreeMap<>();
        List<String> namespaces = new ArrayList<>();
        for (JsonNode tenant : getJson(base + "/admin/v2/tenants", deadline)) {
            // The "pulsar" tenant is the system's (functions, heartbeats): not the user's data.
            if ("pulsar".equals(tenant.asText())) {
                continue;
            }
            for (JsonNode ns : getJson(base + "/admin/v2/namespaces/" + enc(tenant.asText()), deadline)) {
                if (namespaces.size() >= MAX_NAMESPACES) {
                    out.setTruncated(true);
                    break;
                }
                namespaces.add(ns.asText());
            }
        }
        for (String ns : namespaces) {
            for (JsonNode t : getJson(base + "/admin/v2/persistent/" + ns, deadline)) {
                String name = t.asText();
                Matcher m = PARTITION.matcher(name);
                if (m.matches()) {
                    topics.merge(m.group(1), 1, Integer::sum);
                } else {
                    topics.putIfAbsent(name, 0);
                }
            }
        }
        for (var e : topics.entrySet()) {
            if (out.getTopics().size() >= StreamInspection.MAX_TOPICS) {
                out.setTruncated(true);
                break;
            }
            // 0 partitions counted: a simple topic, a single "partition" for the user.
            out.getTopics().add(new StreamInspection.Topic(e.getKey(), Math.max(1, e.getValue())));
        }
    }

    private void readTopic(String base, String topic, int limit, long deadline, StreamInspection out) throws IOException, InterruptedException {
        String[] parts = parse(topic);
        out.setTopic(topic);
        String path = base + "/admin/v2/persistent/" + enc(parts[0]) + "/" + enc(parts[1]) + "/" + enc(parts[2]);
        JsonNode partitioned = getJson(path + "/partitions", deadline);
        int count = partitioned.path("partitions").asInt(0);
        List<String> topicPaths = new ArrayList<>();
        if (count == 0) {
            topicPaths.add(path);
        } else {
            for (int i = 0; i < count; i++) {
                if (topicPaths.size() >= MAX_PARTITIONS_READ) {
                    out.setTruncated(true);
                    break;
                }
                topicPaths.add(path + "-partition-" + i);
            }
        }
        List<StreamInspection.Message> messages = new ArrayList<>();
        for (int i = 0; i < topicPaths.size(); i++) {
            String p = topicPaths.get(i);
            JsonNode stats = getJson(p + "/internalStats", deadline);
            long entries = stats.path("numberOfEntries").asLong(0);
            out.getPartitions().add(new StreamInspection.PartitionInfo(i, null, null, entries));
            for (int n = 1; n <= Math.min(limit, entries); n++) {
                if (System.nanoTime() > deadline) {
                    out.setTruncated(true);
                    break;
                }
                StreamInspection.Message m = examine(p, n, i, deadline);
                if (m == null) {
                    break;
                }
                messages.add(m);
            }
        }
        messages.sort(Comparator.comparing(StreamInspection.Message::getTimestamp, Comparator.nullsFirst(Comparator.naturalOrder())).reversed());
        if (messages.size() > limit) {
            messages = new ArrayList<>(messages.subList(0, limit));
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

    /** The n-th message counting from the most recent; {@code null} if there are no more. */
    private StreamInspection.Message examine(String topicPath, int n, int partition, long deadline) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = get(topicPath + "/examinemessage?initialPosition=latest&messagePosition=" + n, deadline);
        if (response.statusCode() == 404 || response.statusCode() == 412) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw new IOException("pulsar admin answered " + response.statusCode());
        }
        byte[] body = response.body();
        StreamInspection.Message m = new StreamInspection.Message();
        m.setPartition(partition);
        String id = response.headers().firstValue("X-Pulsar-Message-ID").orElse(null);
        m.setId(id);
        if (id != null) {
            String[] ids = id.split(":");
            if (ids.length >= 2) {
                try {
                    // ledger:entry; the entry serves as the "offset" in the current ledger.
                    m.setOffset(Long.parseLong(ids[1]));
                } catch (NumberFormatException ignored) {
                    m.setOffset(null);
                }
            }
        }
        response.headers().firstValue("X-Pulsar-publish-time").ifPresent(t -> m.setTimestamp(instant(t)));
        response.headers().firstValue("X-Pulsar-key").or(() -> response.headers().firstValue("X-Pulsar-partition-key"))
                .ifPresent(k -> m.setKey(Text.of(k.getBytes(StandardCharsets.UTF_8), StreamInspection.MAX_VALUE_BYTES)));
        m.setValueSize((long) body.length);
        m.setValue(Text.of(body, StreamInspection.MAX_VALUE_BYTES));
        m.setValueTruncated(body.length > StreamInspection.MAX_VALUE_BYTES);
        return m;
    }

    static Instant instant(String raw) {
        try {
            return Instant.ofEpochMilli(Long.parseLong(raw.strip()));
        } catch (NumberFormatException e) {
            try {
                return Instant.parse(raw.strip());
            } catch (java.time.format.DateTimeParseException e2) {
                try {
                    return java.time.ZonedDateTime.parse(raw.strip(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                } catch (java.time.format.DateTimeParseException e3) {
                    return null;
                }
            }
        }
    }

    /** {@code [tenant, namespace, name]}; an explicit refusal (400) for anything that does not look like a topic. */
    static String[] parse(String topic) {
        Matcher full = FULL.matcher(topic);
        if (full.matches()) {
            return new String[]{full.group(1), full.group(2), full.group(3)};
        }
        if (SHORT.matcher(topic).matches()) {
            return new String[]{"public", "default", topic};
        }
        throw StandardErrorCodes.STREAM_INVALID.wrapAsException("invalid topic name");
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private JsonNode getJson(String url, long deadline) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = get(url, deadline);
        if (response.statusCode() == 404) {
            throw StandardErrorCodes.STREAM_INVALID.wrapAsException("unknown topic or namespace");
        }
        if (response.statusCode() != 200) {
            throw new IOException("pulsar admin answered " + response.statusCode());
        }
        return this.mapper.readTree(response.body());
    }

    private HttpResponse<byte[]> get(String url, long deadline) throws IOException, InterruptedException {
        long left = Math.max(1, (deadline - System.nanoTime()) / 1_000_000);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(Math.min(left, READ_TIMEOUT.toMillis())))
                .header("Accept", "*/*").GET().build();
        return this.client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }
}
