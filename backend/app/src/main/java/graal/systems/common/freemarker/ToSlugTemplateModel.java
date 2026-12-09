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

import freemarker.template.SimpleScalar;
import freemarker.template.TemplateMethodModelEx;
import freemarker.template.TemplateModelException;
import graal.systems.common.SlugUtils;
import lombok.AllArgsConstructor;

import java.util.List;

@AllArgsConstructor
public class ToSlugTemplateModel implements TemplateMethodModelEx {

    @Override
    public Object exec(List args) throws TemplateModelException {
        if (args.size() != 1) {
            throw new TemplateModelException("Wrong arguments");
        }
        SimpleScalar in = (SimpleScalar) args.get(0);
        return new SimpleScalar(SlugUtils.toSlug(in.getAsString()));
    }
}
