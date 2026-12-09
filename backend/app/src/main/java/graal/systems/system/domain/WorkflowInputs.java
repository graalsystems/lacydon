// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.WorkflowInput;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The declared parameters of a workflow (ADR 0102) : checked when written, applied at each launch. */
public final class WorkflowInputs {

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");
    private static final Set<String> TYPES = Set.of("string", "number", "boolean", "json", "date");
    public static final int MAX_INPUTS = 64;

    private WorkflowInputs() {
    }

    /** Checks the declarations ; {@link IllegalArgumentException} saying what is wrong. */
    public static void check(List<WorkflowInput> inputs) {
        if (inputs == null) {
            return;
        }
        if (inputs.size() > MAX_INPUTS) {
            throw new IllegalArgumentException("au plus " + MAX_INPUTS + " paramètres déclarés");
        }
        Set<String> names = new HashSet<>();
        for (WorkflowInput input : inputs) {
            if (input == null || input.getName() == null || !NAME.matcher(input.getName()).matches()) {
                throw new IllegalArgumentException("nom de paramètre invalide : " + (input == null ? null : input.getName()));
            }
            if (!names.add(input.getName())) {
                throw new IllegalArgumentException("paramètre « " + input.getName() + " » déclaré deux fois");
            }
            if (input.getType() != null && !TYPES.contains(input.getType())) {
                throw new IllegalArgumentException("« " + input.getName() + " » : type « " + input.getType() + " » inconnu (string, number, boolean, json, date)");
            }
            if (input.getAllowed() != null) {
                for (String value : input.getAllowed()) {
                    conform(input, value);
                }
            }
            if (input.getDefaultValue() != null) {
                if (input.getDefaultValue().length() > WorkflowDag.MAX_PARAMETER_VALUE) {
                    throw new IllegalArgumentException("« " + input.getName() + " » : défaut trop long");
                }
                conform(input, input.getDefaultValue());
            }
        }
    }

    /**
     * The parameters of a launch completed by the defaults and checked against the declarations : a required input
     * without value, a value of the wrong type or outside its {@code enum} is refused. Undeclared parameters pass.
     */
    public static List<String> apply(List<WorkflowInput> inputs, List<String> parameters) {
        Map<String, String> given = new LinkedHashMap<>(WorkflowDag.parameters(parameters));
        if (inputs == null || inputs.isEmpty()) {
            return parameters;
        }
        for (WorkflowInput input : inputs) {
            String value = given.get(input.getName());
            if (value == null || value.isEmpty()) {
                if (input.getDefaultValue() != null) {
                    given.put(input.getName(), input.getDefaultValue());
                    continue;
                }
                if (Boolean.TRUE.equals(input.getRequired())) {
                    throw new IllegalArgumentException("le paramètre « " + input.getName() + " » est obligatoire");
                }
                continue;
            }
            conform(input, value);
        }
        List<String> out = new ArrayList<>();
        given.forEach((name, value) -> out.add(name + "=" + value));
        return out;
    }

    private static void conform(WorkflowInput input, String value) {
        String type = input.getType() == null ? "string" : input.getType();
        boolean ok = switch (type) {
            case "number" -> {
                try {
                    new BigDecimal(value.strip());
                    yield true;
                } catch (NumberFormatException e) {
                    yield false;
                }
            }
            case "boolean" -> value.equals("true") || value.equals("false");
            case "json" -> WorkflowDag.literalArray(value) != null || "null".equals(value.strip());
            case "date" -> date(value);
            default -> true;
        };
        if (!ok) {
            throw new IllegalArgumentException("« " + input.getName() + " » : « " + value + " » n'est pas de type " + type);
        }
        if (input.getAllowed() != null && !input.getAllowed().isEmpty() && !input.getAllowed().contains(value)) {
            throw new IllegalArgumentException("« " + input.getName() + " » : « " + value + " » n'est pas une valeur permise");
        }
    }

    private static boolean date(String value) {
        try {
            LocalDate.parse(value);
            return true;
        } catch (RuntimeException e) {
            try {
                OffsetDateTime.parse(value);
                return true;
            } catch (RuntimeException f) {
                return false;
            }
        }
    }
}
