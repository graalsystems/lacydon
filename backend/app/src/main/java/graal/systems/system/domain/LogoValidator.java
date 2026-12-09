package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.w3c.dom.Attr;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * La validation d'un logo televerse (marque blanche, 2026-11-17). Pure : octets + type declare -> la
 * raison du refus, ou vide. Le logo est servi sans authentification a tout visiteur, par l'origine de la
 * console : il doit etre INERTE.
 *
 * <ul>
 *   <li>taille : {@value #MAX_BYTES} octets au plus ;</li>
 *   <li>PNG : signature, bloc IHDR en tete, cote 1 a {@value #MAX_SIDE} px ;</li>
 *   <li>SVG : XML bien forme SANS DOCTYPE (pas d'entite externe, pas de « billion laughs »), racine
 *       {@code svg}, et refuses : tout script, {@code foreignObject}, {@code iframe}/{@code object}/
 *       {@code embed}, animation ({@code animate}, {@code set}), {@code image}, instruction
 *       {@code xml-stylesheet}, gestionnaire {@code on*}, lien ({@code href}) qui ne soit pas un
 *       fragment {@code #id}, {@code url(...)} ou {@code @import} vers autre chose qu'un fragment,
 *       {@code javascript:}.</li>
 * </ul>
 */
public final class LogoValidator {

    public static final int MAX_BYTES = 256 * 1024;
    public static final int MAX_SIDE = 2048;
    public static final String PNG = "image/png";
    public static final String SVG = "image/svg+xml";

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final int MAX_ELEMENTS = 5000;
    private static final Set<String> FORBIDDEN_ELEMENTS = Set.of("script", "foreignobject", "iframe", "object",
            "embed", "animate", "animatetransform", "animatemotion", "set", "image", "audio", "video", "handler",
            "listener", "link", "meta");
    private static final Pattern URL_REF = Pattern.compile("url\\(\\s*['\"]?\\s*([^)'\"\\s]*)", Pattern.CASE_INSENSITIVE);

    private LogoValidator() {
    }

    public static Optional<String> problem(String contentType, byte[] content) {
        if (content == null || content.length == 0) {
            return Optional.of("the logo is empty");
        }
        if (content.length > MAX_BYTES) {
            return Optional.of("the logo is larger than " + MAX_BYTES / 1024 + " KiB");
        }
        String type = contentType == null ? "" : contentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
        return switch (type) {
            case PNG -> png(content);
            case SVG -> svg(content);
            default -> Optional.of("the logo must be image/png or image/svg+xml");
        };
    }

    static Optional<String> png(byte[] c) {
        if (c.length < 33) {
            return Optional.of("not a PNG image");
        }
        for (int i = 0; i < PNG_SIGNATURE.length; i++) {
            if (c[i] != PNG_SIGNATURE[i]) {
                return Optional.of("not a PNG image");
            }
        }
        if (c[12] != 'I' || c[13] != 'H' || c[14] != 'D' || c[15] != 'R') {
            return Optional.of("not a PNG image");
        }
        long width = u32(c, 16);
        long height = u32(c, 20);
        if (width < 1 || height < 1 || width > MAX_SIDE || height > MAX_SIDE) {
            return Optional.of("the logo must be between 1 and " + MAX_SIDE + " pixels on each side");
        }
        return Optional.empty();
    }

    private static long u32(byte[] c, int at) {
        return ((c[at] & 0xFFL) << 24) | ((c[at + 1] & 0xFFL) << 16) | ((c[at + 2] & 0xFFL) << 8) | (c[at + 3] & 0xFFL);
    }

    static Optional<String> svg(byte[] c) {
        org.w3c.dom.Document doc;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(c));
        } catch (Exception e) {
            return Optional.of("the SVG is not well-formed XML without DOCTYPE");
        }
        for (Node n = doc.getFirstChild(); n != null; n = n.getNextSibling()) {
            // Le prologue (xml-stylesheet…) est hors de la racine : il se vérifie ici.
            if (n.getNodeType() == Node.PROCESSING_INSTRUCTION_NODE) {
                return Optional.of("the SVG must not contain processing instructions");
            }
        }
        Element root = doc.getDocumentElement();
        if (!"svg".equals(root.getLocalName()) || !"http://www.w3.org/2000/svg".equals(root.getNamespaceURI())) {
            return Optional.of("the root element must be an SVG <svg>");
        }
        int[] count = {0};
        return walk(root, count);
    }

    private static Optional<String> walk(Node node, int[] count) {
        switch (node.getNodeType()) {
            case Node.PROCESSING_INSTRUCTION_NODE -> {
                return Optional.of("the SVG must not contain processing instructions");
            }
            case Node.ENTITY_REFERENCE_NODE -> {
                return Optional.of("the SVG must not contain entity references");
            }
            case Node.ELEMENT_NODE -> {
                if (++count[0] > MAX_ELEMENTS) {
                    return Optional.of("the SVG has too many elements");
                }
                Element e = (Element) node;
                String name = (e.getLocalName() == null ? e.getTagName() : e.getLocalName()).toLowerCase(Locale.ROOT);
                if (FORBIDDEN_ELEMENTS.contains(name)) {
                    return Optional.of("the SVG must not contain <" + name + ">");
                }
                if ("style".equals(name)) {
                    Optional<String> css = css(e.getTextContent());
                    if (css.isPresent()) {
                        return css;
                    }
                }
                NamedNodeMap attrs = e.getAttributes();
                for (int i = 0; i < attrs.getLength(); i++) {
                    Optional<String> bad = attribute((Attr) attrs.item(i));
                    if (bad.isPresent()) {
                        return bad;
                    }
                }
            }
            default -> {
            }
        }
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            Optional<String> bad = walk(child, count);
            if (bad.isPresent()) {
                return bad;
            }
        }
        return Optional.empty();
    }

    private static Optional<String> attribute(Attr a) {
        String name = (a.getLocalName() == null ? a.getName() : a.getLocalName()).toLowerCase(Locale.ROOT);
        String value = a.getValue() == null ? "" : a.getValue().trim();
        if (name.startsWith("on")) {
            return Optional.of("the SVG must not contain event handlers (" + name + ")");
        }
        if (name.equals("href") && !value.startsWith("#")) {
            return Optional.of("the SVG must not reference anything but a fragment (#id)");
        }
        return css(value);
    }

    /** Un texte CSS ou une valeur d'attribut : ni script, ni import, ni url() hors fragment. */
    private static Optional<String> css(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("javascript:") || lower.contains("@import") || lower.contains("expression(")
                || lower.contains("vbscript:") || lower.contains("data:text/html")) {
            return Optional.of("the SVG must not contain scripts or external imports");
        }
        Matcher m = URL_REF.matcher(text);
        while (m.find()) {
            if (!m.group(1).startsWith("#")) {
                return Optional.of("the SVG must not reference an external resource (url())");
            }
        }
        return Optional.empty();
    }

    /** L'empreinte hexadecimale SHA-256. */
    public static String sha256(byte[] content) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(content);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
