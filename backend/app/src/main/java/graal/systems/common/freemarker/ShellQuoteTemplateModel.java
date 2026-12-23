package graal.systems.common.freemarker;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import freemarker.template.SimpleScalar;
import freemarker.template.TemplateBooleanModel;
import freemarker.template.TemplateMethodModelEx;
import freemarker.template.TemplateModel;
import freemarker.template.TemplateModelException;
import freemarker.template.TemplateNumberModel;
import freemarker.template.TemplateScalarModel;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * {@code shq(value)}: THE single mechanism (SEC-5, 2026-10-06) to put a user value
 * (job or run parameter, file name, module, option, environment variable…) into a
 * bash script rendered by FreeMarker. The value comes out as ONE inert shell word, never interpreted:
 *
 * <ul>
 *   <li>common case: between single quotes, each {@code '} rewritten as {@code '\''} — within
 *       single quotes, bash interprets neither {@code $(…)}, nor backticks, nor {@code ;}, nor {@code
 *       $VAR};</li>
 *   <li>value carrying a control character (newline, carriage return, tab…) or a
 *       Unicode line separator (U+0085, U+2028, U+2029): bash ANSI-C quoting {@code $'…'},
 *       those characters written as UTF-8 bytes {@code \xHH}. The rendered script therefore NEVER contains a
 *       newline coming from the user: a value can neither close a heredoc (line
 *       {@code EOF}), nor break the YAML block {@code run.sh: |-} of the ConfigMap that carries the script
 *       (SnakeYAML treats U+0085/U+2028/U+2029 as line ends).</li>
 * </ul>
 *
 * <p>{@code $'…'} is bash: the {@code *.run.sh.ftl} scripts all start with
 * {@code #!/bin/bash}. The init containers in {@code /bin/sh} do not receive user
 * values in their script: those go through {@code env} (YAML escaped by {@code ?json_string})
 * and the script reads {@code "$VARIABLE"}.</p>
 *
 * <p>The NUL character is refused (a bash string cannot carry it: it would truncate the string).</p>
 */
public class ShellQuoteTemplateModel implements TemplateMethodModelEx {

    @Override
    public Object exec(List args) throws TemplateModelException {
        if (args.size() != 1) {
            throw new TemplateModelException("shq expects a single argument");
        }
        return new SimpleScalar(quote(asString((TemplateModel) args.get(0))));
    }

    private static String asString(TemplateModel model) throws TemplateModelException {
        if (model == null) {
            return "";
        }
        if (model instanceof TemplateScalarModel scalar) {
            String value = scalar.getAsString();
            return value == null ? "" : value;
        }
        if (model instanceof TemplateNumberModel number) {
            return String.valueOf(number.getAsNumber());
        }
        if (model instanceof TemplateBooleanModel bool) {
            return String.valueOf(bool.getAsBoolean());
        }
        throw new TemplateModelException("shq: non-text value (" + model.getClass().getSimpleName() + ")");
    }

    /** The value, as one inert bash word. */
    public static String quote(String value) throws TemplateModelException {
        if (value.indexOf('\0') >= 0) {
            throw new TemplateModelException("shq: NUL character refused in a value passed to the shell");
        }
        if (value.codePoints().noneMatch(ShellQuoteTemplateModel::needsAnsiC)) {
            return "'" + value.replace("'", "'\\''") + "'";
        }
        StringBuilder out = new StringBuilder("$'");
        value.codePoints().forEach(cp -> {
            if (cp == '\\') {
                out.append("\\\\");
            } else if (cp == '\'') {
                out.append("\\'");
            } else if (needsAnsiC(cp)) {
                for (byte b : new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8)) {
                    out.append(String.format("\\x%02X", b & 0xFF));
                }
            } else {
                out.appendCodePoint(cp);
            }
        });
        return out.append('\'').toString();
    }

    private static boolean needsAnsiC(int cp) {
        return cp < 0x20 || (cp >= 0x7F && cp <= 0x9F) || cp == 0x2028 || cp == 0x2029 || cp == 0xFEFF;
    }
}
