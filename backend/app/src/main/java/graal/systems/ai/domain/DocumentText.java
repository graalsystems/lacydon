package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Le texte d'un fichier à indexer : PDF (PDFBox, Apache-2.0 — le texte seulement, sans OCR), texte,
 * Markdown, CSV, JSON, HTML (balises retirées). Un autre format est refusé en 400 nommé ; un fichier
 * texte qui n'est pas de l'UTF-8 aussi.
 */
public final class DocumentText {

    /** Plafond d'un fichier : 20 Mio. */
    public static final int MAX_BYTES = 20 * 1024 * 1024;

    private DocumentText() {
    }

    public static String extract(String filename, String mimeType, byte[] content) {
        if (content == null || content.length == 0) {
            throw AiException.badRequest("RAG_DOCUMENT_EMPTY", "The file is empty");
        }
        if (content.length > MAX_BYTES) {
            throw AiException.badRequest("RAG_DOCUMENT_TOO_LARGE", "The file is larger than " + MAX_BYTES + " bytes");
        }
        String name = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        String mime = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        if (name.endsWith(".pdf") || mime.equals("application/pdf") || isPdf(content)) {
            return pdf(content);
        }
        if (name.endsWith(".txt") || name.endsWith(".md") || name.endsWith(".markdown") || name.endsWith(".csv")
                || name.endsWith(".json") || name.endsWith(".log") || mime.startsWith("text/") || mime.equals("application/json")) {
            return utf8(content);
        }
        if (name.endsWith(".html") || name.endsWith(".htm")) {
            return utf8(content).replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ").replaceAll("<[^>]+>", " ");
        }
        throw AiException.badRequest("RAG_DOCUMENT_UNSUPPORTED", "Unsupported file type: PDF, text, Markdown, CSV, JSON or HTML expected");
    }

    static boolean isPdf(byte[] content) {
        return content.length > 4 && content[0] == '%' && content[1] == 'P' && content[2] == 'D' && content[3] == 'F';
    }

    static String pdf(byte[] content) {
        try (PDDocument document = Loader.loadPDF(new RandomAccessReadBuffer(content))) {
            if (document.isEncrypted()) {
                throw AiException.badRequest("RAG_DOCUMENT_UNSUPPORTED", "Encrypted PDF documents are not indexed");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(document);
        } catch (IOException e) {
            throw AiException.badRequest("RAG_DOCUMENT_UNREADABLE", "The PDF document cannot be read: " + e.getMessage());
        }
    }

    static String utf8(byte[] content) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw AiException.badRequest("RAG_DOCUMENT_UNREADABLE", "The text file is not UTF-8");
        }
    }
}
