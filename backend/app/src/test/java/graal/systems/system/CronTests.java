package graal.systems.system;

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

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class CronTests {

    @Test
    public void value() {

        assertThat(Crons.everyDayAtMidnight().asString()).isEqualTo("0 0 * * *");

    }

    @Test
    public void equals() {

        assertThat(Crons.everyDayAtMidnight()).isEqualTo(Crons.everyDayAtMidnight());
        assertThat(Crons.everyDayAtMidnight()).isEqualTo(Crons.parse("0 0 * * *"));
        assertThat(Crons.parse("0 0 * * *")).isEqualTo(Crons.parse("0 0 * * *"));

    }

    @Test
    public void hasCode() {

        Map<Cron, Long> collect = Stream.of(Crons.everyDayAtMidnight(), Crons.everyDayAtMidnight(), Crons.everyDayAtMidnight(), Crons.parse("0 0 1 * *"))
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));

        assertThat(collect)
                .hasSize(2)
                .containsEntry(Crons.everyDayAtMidnight(), 3L)
                .containsEntry(Crons.parse("0 0 1 * *"), 1L);

    }
}
