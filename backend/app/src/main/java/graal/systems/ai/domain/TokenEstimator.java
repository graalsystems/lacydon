package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;
import java.util.Map;

/**
 * Une estimation des jetons d'un texte, quand l'amont ne rend pas son {@code usage} (ou AVANT
 * l'appel, pour réserver le budget) : un jeton pour quatre caractères, arrondi au-dessus, plus quatre
 * jetons de structure par message. C'est l'ordre de grandeur des tokenizers BPE sur du français et
 * de l'anglais ; la réconciliation, après l'appel, prend le compte de l'amont quand il existe.
 */
public final class TokenEstimator {

    private TokenEstimator() {
    }

    public static int ofText(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (text.length() + 3) / 4;
    }

    /** Les messages d'une conversation OpenAI : contenu texte, ou parties {@code {type:text,text}}. */
    public static int ofMessages(List<Map<String, Object>> messages) {
        int total = 0;
        for (Map<String, Object> message : messages) {
            total += 4 + ofText(textOf(message.get("content")));
        }
        return total;
    }

    @SuppressWarnings("unchecked")
    static String textOf(Object content) {
        if (content instanceof String s) {
            return s;
        }
        if (content instanceof List<?> parts) {
            StringBuilder out = new StringBuilder();
            for (Object part : parts) {
                if (part instanceof Map<?, ?> map && map.get("text") instanceof String text) {
                    out.append(text);
                }
            }
            return out.toString();
        }
        return "";
    }
}
