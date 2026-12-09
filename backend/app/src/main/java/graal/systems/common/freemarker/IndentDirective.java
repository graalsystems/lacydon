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

import freemarker.core.Environment;
import freemarker.template.*;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.io.StringWriter;
import java.util.Iterator;
import java.util.Map;

public class IndentDirective implements TemplateDirectiveModel {

    private static final String COUNT = "count";

    public void execute(Environment environment, Map parameters, TemplateModel[] templateModels,
                        TemplateDirectiveBody body)
            throws TemplateException, IOException {
        Integer count = null;
        final Iterator iterator = parameters.entrySet().iterator();
        while (iterator.hasNext()) {
            final Map.Entry entry = (Map.Entry) iterator.next();
            final String name = (String) entry.getKey();
            final TemplateModel value = (TemplateModel) entry.getValue();

            if (name.equals(COUNT) == true) {
                if (value instanceof TemplateNumberModel == false) {
                    throw new TemplateModelException("The \"" + COUNT + "\" parameter " + "must be a number");
                }
                count = ((TemplateNumberModel) value).getAsNumber().intValue();
                if (count < 0) {
                    throw new TemplateModelException("The \"" + COUNT + "\" parameter " + "cannot be negative");
                }
            } else {
                throw new TemplateModelException("Unsupported parameter '" + name + "'");
            }
        }
        if (count == null) {
            throw new TemplateModelException("The required \"" + COUNT + "\" parameter" + "is missing");
        }

        final String indentation = StringUtils.repeat(' ', count);
        final StringWriter writer = new StringWriter();
        body.render(writer);
        final String string = writer.toString();
        final String lineFeed = "\n";
        final boolean containsLineFeed = string.contains(lineFeed) == true;
        final String[] tokens = string.split(lineFeed);
        for (String token : tokens) {
            if (!"".equalsIgnoreCase(token)) {
                environment.getOut().write(indentation + token + (containsLineFeed == true ? lineFeed : ""));
            } else {
                environment.getOut().write(token + (containsLineFeed == true ? lineFeed : ""));
            }
        }
    }
}
