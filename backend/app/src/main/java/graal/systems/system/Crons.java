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

import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.parser.CronParser;

public abstract class Crons {

    public final static CronParser CRON_PARSER = new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX));

    private final static com.cronutils.model.Cron EVERY_DAY_AT_MIDNIGHT = CRON_PARSER.parse("0 0 * * *");

    public static Cron everyDayAtMidnight() {
        return new Cron(EVERY_DAY_AT_MIDNIGHT);
    }

    public static Cron parse(String expression) {
        return new Cron(CRON_PARSER.parse(expression));
    }
}
