package graal.systems.common;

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

import tools.jackson.databind.ObjectMapper;
import freemarker.ext.beans.BeansWrapper;
import freemarker.template.*;
import graal.systems.common.freemarker.IndentDirective;
import graal.systems.common.freemarker.ShellQuoteTemplateModel;
import graal.systems.common.freemarker.ToJsonTemplateModel;
import graal.systems.common.freemarker.ToSlugTemplateModel;
import graal.systems.common.freemarker.ToTextTemplateModel;
import lombok.extern.slf4j.Slf4j;
import no.api.freemarker.java8.Java8ObjectWrapper;
import org.apache.commons.io.IOUtils;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
public class FreemarkerRenderer {

    private Version freeMarkerVersion = Configuration.VERSION_2_3_29;
    private Configuration freeMarkerConfiguration;

    private final Optional<ObjectMapper> objectMapper;

    public FreemarkerRenderer(Optional<ObjectMapper> objectMapper) {
        this.objectMapper = objectMapper;
        this.freeMarkerConfiguration = new Configuration(freeMarkerVersion);
        this.freeMarkerConfiguration.setClassForTemplateLoading(getClass(), "/templates");
        // Recommended settings for new projects:
        this.freeMarkerConfiguration.setDefaultEncoding("UTF-8");
        this.freeMarkerConfiguration.setTemplateExceptionHandler(TemplateExceptionHandler.RETHROW_HANDLER);
        this.freeMarkerConfiguration.setLogTemplateExceptions(false);
        this.freeMarkerConfiguration.setWrapUncheckedExceptions(true);
        this.freeMarkerConfiguration.setFallbackOnNullLoopVariable(false);
        this.freeMarkerConfiguration.setSharedVariable("indent", new IndentDirective());
        // SEC-5 (2026-10-06) : le seul moyen de poser une valeur utilisateur dans un script shell.
        this.freeMarkerConfiguration.setSharedVariable("shq", new ShellQuoteTemplateModel());
        this.freeMarkerConfiguration.setObjectWrapper(new Java8ObjectWrapper(this.freeMarkerVersion));
    }

    private InputStream render(Template freemarkerTemplate, Map<String, Object> model) throws TemplateException, IOException {
        BeansWrapper wrapper = new BeansWrapper(this.freeMarkerVersion);
        TemplateModel statics = wrapper.getStaticModels();
        Map<String, Object> map = new HashMap<>(model);
        map.put("statics", statics);
        map.put("to_json", new ToJsonTemplateModel(this.objectMapper.orElseGet(ObjectMapper::new)));
        map.put("to_slug", new ToSlugTemplateModel());
        map.put("to_text", new ToTextTemplateModel());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        freemarkerTemplate
                .process(map, new OutputStreamWriter(out));
        byte[] buf = out.toByteArray();
        if (log.isTraceEnabled()) {
            log.trace(new String(buf));
        }
        return new ByteArrayInputStream(buf);
    }

    public String renderFromString(String templateAsString, Map<String, Object> model) {
        try {
            Template freemarkerTemplate = new Template("dynamic", new StringReader(templateAsString),
                    this.freeMarkerConfiguration);
            return IOUtils.toString(render(freemarkerTemplate, model), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("Can not render template", e);
            throw new RuntimeException(e);
        }
    }

    public InputStream renderFromTemplate(String templateName, Map<String, Object> model) {
        try {
            Template freemarkerTemplate = this.freeMarkerConfiguration.getTemplate(templateName, Locale.ROOT);
            return render(freemarkerTemplate, model);
        } catch (Exception e) {
            log.error("Can not render template", e);
            throw new RuntimeException(e);
        }
    }

    public String renderFromTemplateAsString(String templateName, Map<String, Object> model) {
        log.debug("Rendering template {}", templateName);
        try {
            return IOUtils.toString(renderFromTemplate(templateName, model), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("Can not render template", e);
            throw new RuntimeException(e);
        }
    }
}
