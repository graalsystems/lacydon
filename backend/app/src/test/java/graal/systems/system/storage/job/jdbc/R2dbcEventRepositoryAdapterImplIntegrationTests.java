package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */


import org.springframework.test.context.ActiveProfiles;
import com.ninja_squad.dbsetup.DbSetup;
import com.ninja_squad.dbsetup.DbSetupTracker;
import com.ninja_squad.dbsetup.destination.Destination;
import com.ninja_squad.dbsetup.operation.CompositeOperation;
import graal.systems.system.Event;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.EventRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcEventRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private EventRepositoryAdapter eventRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.event"))));
    }

    @Test
    public void findEventsForObjectTypeAndId() {

        // Given
        Tenant tenant = getTenant();
        Event event1 = this.eventRepositoryAdapter.createUniqueEventForObjectTypeAndId(tenant, getEvent1()).block();
        Event event2 = this.eventRepositoryAdapter.createUniqueEventForObjectTypeAndId(tenant, getEvent2()).block();
        this.eventRepositoryAdapter.createUniqueEventForObjectTypeAndId(tenant, getEvent3()).block();

        // When
        List<Event> results = this.eventRepositoryAdapter.findEventsForObjectTypeAndId(tenant, "run", "1").collectList().block();

        // Then
        assertThat(results).containsExactly(event1, event2);
    }

    @Test
    public void createSameEvent() {

        // Given
        Tenant tenant = getTenant();
        Event leSameEvent = getEvent1();
        this.eventRepositoryAdapter.createUniqueEventForObjectTypeAndId(tenant, leSameEvent).block();

        // When
        Event event2 = this.eventRepositoryAdapter.createUniqueEventForObjectTypeAndId(tenant, leSameEvent).block();

        // Then
        assertThat(event2).isNull();
    }

    private Event getEvent1() {
        Event event = new Event();
        event.setId("id1");
        event.setType("type1");
        event.setAt(Instant.now().truncatedTo(ChronoUnit.MICROS));
        event.setObjectId("1");
        event.setObjectType("run");
        event.setMessage("dont care");
        return event;
    }

    private Event getEvent2() {
        Event event = new Event();
        event.setId("id2");
        event.setType("type2");
        event.setAt(Instant.now().truncatedTo(ChronoUnit.MICROS));
        event.setObjectId("1");
        event.setObjectType("run");
        event.setMessage("dont care");
        return event;
    }

    private Event getEvent3() {
        Event event = new Event();
        event.setId("id3");
        event.setType("test");
        event.setAt(Instant.now().truncatedTo(ChronoUnit.MICROS));
        event.setObjectId("3");
        event.setObjectType("run");
        event.setMessage("dont care");
        return event;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
