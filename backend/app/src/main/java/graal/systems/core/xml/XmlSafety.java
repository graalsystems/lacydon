package graal.systems.core.xml;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.w3c.dom.Document;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;

/**
 * The ONLY way to read XML coming from a user in graal-api (ADR 0105, lot H5: Oozie workflows). A
 * default {@link DocumentBuilderFactory} resolves external entities (XXE: reading local files, requests
 * to the internal network) and expands internal entities without bound ("billion laughs"); here:
 * <ul>
 *   <li>any {@code DOCTYPE} declaration is refused ({@code disallow-doctype-decl}) — which closes XXE and
 *       entity expansion at the root;</li>
 *   <li>external general and parameter entities turned off, external DTD never loaded, XInclude off, empty
 *       external access for DTD and schema, secure processing (JDK limits);</li>
 *   <li>size bounded BEFORE parsing.</li>
 * </ul>
 * A refused input throws {@link IllegalArgumentException} with a message without the content.
 */
public final class XmlSafety {

    private XmlSafety() {
    }

    /** A hardened factory (namespaces enabled: elements are read by their local name). */
    public static DocumentBuilderFactory factory() {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        try {
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("JDK XML parser without the expected protections", e);
        }
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        f.setXIncludeAware(false);
        f.setExpandEntityReferences(false);
        f.setNamespaceAware(true);
        return f;
    }

    /** Parses {@code xml} (at most {@code maxBytes} bytes in UTF-8); {@code what} names the input in the error. */
    public static Document parse(String xml, int maxBytes, String what) {
        if (xml == null || xml.isBlank()) {
            throw new IllegalArgumentException(what + ": empty document");
        }
        if (xml.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException(what + ": more than " + maxBytes + " bytes");
        }
        try {
            DocumentBuilder builder = factory().newDocumentBuilder();
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler()); // no "[Fatal Error]" on stderr
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (SAXException e) {
            // The parser message does not quote the content (line, column, rule): it helps to fix it.
            String reason = e.getMessage() == null ? "unreadable XML" : e.getMessage();
            throw new IllegalArgumentException(what + ": XML refused (" + (reason.length() > 200 ? reason.substring(0, 200) : reason) + ")");
        } catch (ParserConfigurationException | IOException e) {
            throw new IllegalArgumentException(what + ": unreadable XML");
        }
    }
}
