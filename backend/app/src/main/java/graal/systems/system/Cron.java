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

import com.cronutils.model.definition.CronDefinition;
import com.cronutils.model.field.CronField;
import com.google.common.collect.Lists;

import java.io.Serializable;
import java.util.List;

/**
 * Well, com.cronutils.model.Cron has no equals or hashCode. So...
 */
public class Cron extends com.cronutils.model.SingleCron implements Serializable {

    public Cron(CronDefinition cronDefinition, List<CronField> fields) {
        super(cronDefinition, fields);
    }

    public Cron(com.cronutils.model.Cron cron) {
        super(cron.getCronDefinition(), Lists.newArrayList(cron.retrieveFieldsAsMap().values()));
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        Cron that = (Cron) o;

        return asString() != null ? asString().equals(that.asString()) : that.asString() == null;
    }

    @Override
    public int hashCode() {
        return asString().hashCode();
    }
}
