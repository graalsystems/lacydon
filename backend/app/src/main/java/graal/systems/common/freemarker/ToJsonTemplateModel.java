package graal.systems.common.freemarker;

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

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import freemarker.template.SimpleScalar;
import freemarker.template.TemplateMethodModelEx;
import freemarker.template.TemplateModelException;
import lombok.AllArgsConstructor;

import java.util.List;

@AllArgsConstructor
public class ToJsonTemplateModel implements TemplateMethodModelEx {

    private final ObjectMapper objectMapper;

    @Override
    public Object exec(List args) throws TemplateModelException {
        if (args.size() != 1) {
            throw new TemplateModelException("Wrong arguments");
        }
        JsonNode in = (JsonNode) args.get(0);
        try {
            return new SimpleScalar(this.objectMapper.writeValueAsString(in));
        } catch (JacksonException e) {
            throw new TemplateModelException(e);
        }
    }
}
