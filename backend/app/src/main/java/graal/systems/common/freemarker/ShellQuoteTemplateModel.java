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
 * {@code shq(valeur)} : LE mécanisme unique (SEC-5, 2026-10-06) pour poser une valeur de l'utilisateur
 * (paramètre de job ou de run, nom de fichier, module, option, variable d'environnement…) dans un
 * script bash rendu par FreeMarker. La valeur sort en UN mot shell inerte, jamais interprété :
 *
 * <ul>
 *   <li>cas courant : entre apostrophes, chaque {@code '} réécrit {@code '\''} — dans des
 *       apostrophes, bash n'interprète ni {@code $(…)}, ni accent grave, ni {@code ;}, ni {@code $VAR} ;</li>
 *   <li>valeur qui porte un caractère de contrôle (saut de ligne, retour chariot, tabulation…) ou un
 *       séparateur de ligne Unicode (U+0085, U+2028, U+2029) : quotation ANSI-C de bash {@code $'…'},
 *       ces caractères écrits en octets UTF-8 {@code \xHH}. Le script rendu ne contient donc JAMAIS de
 *       saut de ligne venu de l'utilisateur : une valeur ne peut ni fermer un heredoc (ligne
 *       {@code EOF}), ni casser le bloc YAML {@code run.sh: |-} de la ConfigMap qui porte le script
 *       (SnakeYAML tient U+0085/U+2028/U+2029 pour des fins de ligne).</li>
 * </ul>
 *
 * <p>{@code $'…'} est du bash : les scripts {@code *.run.sh.ftl} commencent tous par
 * {@code #!/bin/bash}. Les init-containers en {@code /bin/sh} ne reçoivent pas de valeur
 * utilisateur dans leur script : elles passent par {@code env} (YAML échappé par {@code ?json_string})
 * et le script lit {@code "$VARIABLE"}.</p>
 *
 * <p>Le caractère NUL est refusé (une chaîne bash ne peut pas le porter : il la tronquerait).</p>
 */
public class ShellQuoteTemplateModel implements TemplateMethodModelEx {

    @Override
    public Object exec(List args) throws TemplateModelException {
        if (args.size() != 1) {
            throw new TemplateModelException("shq attend un seul argument");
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
        throw new TemplateModelException("shq : valeur non textuelle (" + model.getClass().getSimpleName() + ")");
    }

    /** La valeur, en un mot bash inerte. */
    public static String quote(String value) throws TemplateModelException {
        if (value.indexOf('\0') >= 0) {
            throw new TemplateModelException("shq : caractère NUL refusé dans une valeur passée au shell");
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
