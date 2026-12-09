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
 * La SEULE façon de lire un XML venu d'un utilisateur dans graal-api (ADR 0105, lot H5 : workflows Oozie). Un
 * {@link DocumentBuilderFactory} par défaut résout les entités externes (XXE : lecture de fichiers locaux, requêtes
 * vers le réseau interne) et développe les entités internes sans borne (« billion laughs ») ; ici :
 * <ul>
 *   <li>toute déclaration {@code DOCTYPE} est refusée ({@code disallow-doctype-decl}) — ce qui ferme XXE et
 *       l'expansion d'entités à la racine ;</li>
 *   <li>entités externes générales et paramètres coupées, DTD externe jamais chargée, XInclude coupé, accès
 *       externe vide pour DTD et schéma, traitement sécurisé (limites du JDK) ;</li>
 *   <li>taille bornée AVANT l'analyse.</li>
 * </ul>
 * Une entrée refusée lève {@link IllegalArgumentException} avec un message sans le contenu.
 */
public final class XmlSafety {

    private XmlSafety() {
    }

    /** Une fabrique durcie (espaces de noms activés : les éléments se lisent par leur nom local). */
    public static DocumentBuilderFactory factory() {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        try {
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("analyseur XML du JDK sans les protections attendues", e);
        }
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        f.setXIncludeAware(false);
        f.setExpandEntityReferences(false);
        f.setNamespaceAware(true);
        return f;
    }

    /** Analyse {@code xml} (au plus {@code maxBytes} octets en UTF-8) ; {@code what} nomme l'entrée dans l'erreur. */
    public static Document parse(String xml, int maxBytes, String what) {
        if (xml == null || xml.isBlank()) {
            throw new IllegalArgumentException(what + " : document vide");
        }
        if (xml.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException(what + " : plus de " + maxBytes + " octets");
        }
        try {
            DocumentBuilder builder = factory().newDocumentBuilder();
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler()); // pas de « [Fatal Error] » sur stderr
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (SAXException e) {
            // Le message de l'analyseur ne cite pas le contenu (ligne, colonne, règle) : il aide à corriger.
            String reason = e.getMessage() == null ? "XML illisible" : e.getMessage();
            throw new IllegalArgumentException(what + " : XML refusé (" + (reason.length() > 200 ? reason.substring(0, 200) : reason) + ")");
        } catch (ParserConfigurationException | IOException e) {
            throw new IllegalArgumentException(what + " : XML illisible");
        }
    }
}
