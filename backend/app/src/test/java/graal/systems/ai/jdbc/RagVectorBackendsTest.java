package graal.systems.ai.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.RagChunk;
import graal.systems.ai.RagDocument;
import graal.systems.ai.RagHit;
import graal.systems.ai.RagIndex;
import graal.systems.app.liquibase.GraalMigrations;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The two RAG search engines against REAL PostgreSQL instances migrated by Liquibase: with pgvector
 * ({@code pgvector/pgvector:pg16}) the extension is installed, a partial HNSW index is created per RAG
 * index and the planner uses it; without ({@code postgres:16-alpine}), cosine similarity is
 * computed in SQL. Both return the same ranking.
 *
 * <p>Starts its own containers: skipped without Docker ({@code disabledWithoutDocker}), like
 * {@code ExternalEnginesContainersTest}. Tekton CI has no Docker (PostgreSQL as a sidecar): without
 * this, `graal-api-nzwlx` failed with "Could not find a valid Docker environment" (2026-10-15).</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class RagVectorBackendsTest {

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pgvector/pgvector:pg16", "postgres:16-alpine"})
    @DisplayName("same ranking with or without pgvector; the partial HNSW index only exists with pgvector")
    void bothBackendsRankTheSame(String image) throws Exception {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("graal").withUsername("graal").withPassword("graal")) {
            postgres.start();
            PGSimpleDataSource dataSource = new PGSimpleDataSource();
            dataSource.setUrl(postgres.getJdbcUrl());
            dataSource.setUser("graal");
            dataSource.setPassword("graal");
            GraalMigrations migrations = new GraalMigrations(dataSource, "graal", Map.of());
            migrations.setResourceLoader(new DefaultResourceLoader());
            migrations.afterPropertiesSet();

            ConnectionFactory factory = ConnectionFactories.get("r2dbc:postgresql://graal:graal@" + postgres.getHost() + ":"
                    + postgres.getMappedPort(5432) + "/graal?sslMode=disable");
            R2dbcRagRepositoryAdapterImpl repository = new R2dbcRagRepositoryAdapterImpl(DatabaseClient.create(factory),
                    new R2dbcTransactionManager(factory), JsonMapper.builder().build());
            boolean pgvector = image.startsWith("pgvector");
            assertThat(repository.vectorBackend().block()).isEqualTo(pgvector ? "pgvector" : "portable");

            Instant now = Instant.now();
            RagIndex index = repository.createIndex(new RagIndex(UUID.randomUUID().toString(), "t-rag", "p-rag", "idx", null, "m", null,
                    1000, 100, null, 0, 0, now, now)).block();
            RagIndex fixed = repository.fixDimension(index, 3).block();
            assertThat(fixed.dimension()).isEqualTo(3);
            assertThat(fixed.backend()).isEqualTo(pgvector ? "pgvector" : "portable");

            String doc = UUID.randomUUID().toString();
            List<RagChunk> chunks = List.of(
                    new RagChunk("c-un-" + doc, "t-rag", index.id(), doc, 0, "un", new float[]{1, 0, 0}),
                    new RagChunk("c-two-" + doc, "t-rag", index.id(), doc, 1, "two", new float[]{0, 1, 0}),
                    new RagChunk("c-three-" + doc, "t-rag", index.id(), doc, 2, "three", new float[]{0.9f, 0.1f, 0}));
            repository.saveDocument(new RagDocument(doc, "t-rag", index.id(), "doc", "src", "text/plain", 10, 3, Map.of(), now), chunks).block();
            // another tenant, same index: never returned
            repository.saveDocument(new RagDocument("other-" + doc, "t-other", index.id(), "other", "src", "text/plain", 1, 1, Map.of(), now),
                    List.of(new RagChunk("c-other-" + doc, "t-other", index.id(), "other-" + doc, 0, "other", new float[]{1, 0, 0}))).block();

            List<RagHit> hits = repository.search(fixed, new float[]{1, 0, 0}, 2).collectList().block();
            assertThat(hits).extracting(RagHit::content).containsExactly("un", "three");
            assertThat(hits.getFirst().score()).isGreaterThan(0.999);
            assertThat(hits.get(1).score()).isBetween(0.98, 0.999);

            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                try (ResultSet rs = statement.executeQuery("select count(*) from pg_indexes where schemaname = 's_ai' and indexname = '"
                        + R2dbcRagRepositoryAdapterImpl.hnswName(index.id()) + "'")) {
                    rs.next();
                    assertThat(rs.getInt(1)).isEqualTo(pgvector ? 1 : 0);
                }
                if (pgvector) {
                    statement.execute("set enable_seqscan = off");
                    StringBuilder plan = new StringBuilder();
                    try (ResultSet rs = statement.executeQuery("explain select id from s_ai.rag_chunk where index_id = '" + index.id()
                            + "' order by (embedding::vector(3)) <=> '[1,0,0]'::vector(3) limit 2")) {
                        while (rs.next()) {
                            plan.append(rs.getString(1)).append('\n');
                        }
                    }
                    assertThat(plan.toString()).as("the query planner takes the HNSW index").contains(R2dbcRagRepositoryAdapterImpl.hnswName(index.id()));
                }
            }
            assertThat(repository.deleteIndex("t-rag", index.id()).block()).isTrue();
            assertThat(repository.findIndex("t-rag", index.id()).blockOptional()).isEmpty();
        }
    }
}
