package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ProjectBundle.Reference;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How a bundle writes what a text cites (ADR 0137): {@code @{kind:name}}, inside any string.
 *
 * <p>A reference is a run of an ODD number of {@code @} before <code>{</code>. A text of the user that looks like one has
 * its run doubled, so it is even and comes back unchanged. In the name, {@code \} and <code>}</code> are escaped: any
 * name survives.</p>
 */
public final class ReferenceText {

    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    /** Bounded, above any identifier: a text made of openings alone would be read to its end from each of them. */
    private static final Pattern SECRET_TEMPLATE = Pattern.compile("\\$\\{secret:([^}]{1,200})\\}");
    private static final Pattern KIND = Pattern.compile("\\??[a-z][a-z-]*");
    /** Below this, an identifier that is not a UUID is only recognised when it is the whole text: a short one is a word. */
    static final int DISTINCTIVE_LENGTH = 16;

    private ReferenceText() {
    }

    /**
     * The identifiers of an installation, prepared once for all the texts: searching a text costs its length, never the
     * number of identifiers (a tenant has tens of thousands).
     */
    public static final class Identifiers {
        private final Set<String> all;
        /** The lengths of those found inside a longer text without being a UUID, in order. */
        private final int[] lengths;

        private Identifiers(Set<String> all) {
            this.all = all;
            this.lengths = all.stream()
                    .filter(id -> id.length() >= DISTINCTIVE_LENGTH && !UUID.matcher(id).matches() && id.chars().anyMatch(Character::isDigit))
                    .mapToInt(String::length).distinct().sorted().toArray();
        }

        public static Identifiers of(Collection<String> identifiers) {
            return new Identifiers(new HashSet<>(identifiers));
        }
    }

    private record Span(int start, int end) {
    }

    private static boolean boundary(String text, int at) {
        return at < 0 || at >= text.length() || !Character.isLetterOrDigit(text.charAt(at));
    }

    /** Where {@code text} holds one of the identifiers: the longest first, never overlapping. */
    private static List<Span> spans(String text, Identifiers identifiers) {
        List<Span> found = new ArrayList<>();
        if (identifiers.all.contains(text)) {
            found.add(new Span(0, text.length()));
            return found;
        }
        Matcher uuid = UUID.matcher(text);
        while (uuid.find()) {
            if (identifiers.all.contains(uuid.group())) {
                found.add(new Span(uuid.start(), uuid.end()));
            }
        }
        Matcher secret = SECRET_TEMPLATE.matcher(text);
        while (secret.find()) {
            if (identifiers.all.contains(secret.group(1))) {
                found.add(new Span(secret.start(1), secret.end(1)));
            }
        }
        // The others: from each start of a word, the few lengths that such an identifier has.
        int[] lengths = identifiers.lengths;
        for (int at = 0; lengths.length > 0 && at <= text.length() - lengths[0]; at++) {
            if (!boundary(text, at - 1)) {
                continue;
            }
            for (int length : lengths) {
                int end = at + length;
                if (end > text.length()) {
                    break;
                }
                if (boundary(text, end) && identifiers.all.contains(text.substring(at, end))) {
                    found.add(new Span(at, end));
                }
            }
        }
        found.sort(Comparator.comparingInt(Span::start).thenComparing(Comparator.comparingInt(Span::end).reversed()));
        List<Span> kept = new ArrayList<>();
        int free = 0;
        for (Span span : found) {
            if (span.start() >= free) {
                kept.add(span);
                free = span.end();
            }
        }
        return kept;
    }

    /** The identifiers that {@code text} cites, in the order of the text. */
    public static List<String> cited(String text, Identifiers identifiers) {
        return spans(text, identifiers).stream().map(s -> text.substring(s.start(), s.end())).toList();
    }

    /**
     * {@code text} as a bundle writes it: each identifier replaced by its reference, the rest escaped.
     *
     * @param references what each identifier found is written as; {@code identifiers} are its keys, prepared
     */
    public static String write(String text, Identifiers identifiers, Map<String, Reference> references) {
        StringBuilder out = new StringBuilder();
        int from = 0;
        for (Span span : spans(text, identifiers)) {
            out.append(escape(text.substring(from, span.start()), true));
            out.append(token(references.get(text.substring(span.start(), span.end()))));
            from = span.end();
        }
        return out.append(escape(text.substring(from), false)).toString();
    }

    public static String token(Reference reference) {
        return "@{" + reference.kind() + ':' + reference.name().replace("\\", "\\\\").replace("}", "\\}") + '}';
    }

    private static String escape(String literal, boolean referenceFollows) {
        StringBuilder out = new StringBuilder(literal.length());
        int at = 0;
        while (at < literal.length()) {
            char c = literal.charAt(at);
            if (c != '@') {
                out.append(c);
                at++;
                continue;
            }
            int end = at;
            while (end < literal.length() && literal.charAt(end) == '@') {
                end++;
            }
            boolean doubled = end == literal.length() ? referenceFollows : literal.charAt(end) == '{';
            out.append("@".repeat((end - at) * (doubled ? 2 : 1)));
            at = end;
        }
        return out.toString();
    }

    /**
     * The text back from its written form, each reference replaced by what {@code resolve} gives for it.
     *
     * @throws IllegalArgumentException when a reference is not well formed
     */
    public static String read(String written, Function<Reference, String> resolve) {
        StringBuilder out = new StringBuilder(written.length());
        int at = 0;
        while (at < written.length()) {
            char c = written.charAt(at);
            if (c != '@') {
                out.append(c);
                at++;
                continue;
            }
            int end = at;
            while (end < written.length() && written.charAt(end) == '@') {
                end++;
            }
            if (end == written.length() || written.charAt(end) != '{') {
                out.append(written, at, end);
                at = end;
                continue;
            }
            int run = end - at;
            out.append("@".repeat(run / 2));
            if (run % 2 == 0) {
                at = end;
                continue;
            }
            int colon = written.indexOf(':', end + 1);
            String kind = colon < 0 ? "" : written.substring(end + 1, colon);
            if (!KIND.matcher(kind).matches()) {
                throw new IllegalArgumentException("not a reference: " + excerpt(written, at));
            }
            StringBuilder name = new StringBuilder();
            int i = colon + 1;
            while (i < written.length() && written.charAt(i) != '}') {
                if (written.charAt(i) == '\\' && i + 1 < written.length()) {
                    i++;
                }
                name.append(written.charAt(i++));
            }
            if (i == written.length()) {
                throw new IllegalArgumentException("unterminated reference: " + excerpt(written, at));
            }
            if (name.isEmpty()) {
                throw new IllegalArgumentException("a reference without a name: " + excerpt(written, at));
            }
            out.append(resolve.apply(new Reference(kind, name.toString())));
            at = i + 1;
        }
        return out.toString();
    }

    private static String excerpt(String text, int from) {
        return text.substring(from, Math.min(text.length(), from + 40));
    }
}
