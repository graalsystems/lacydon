package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Marque blanche avant connexion (2026-11-17) : un logo televerse est servi sans authentification par
 * l'origine de la console ; il doit etre INERTE. La validation est pure, ses refus nommes.
 */
class LogoValidatorTest {

    static final String NS = "xmlns=\"http://www.w3.org/2000/svg\"";

    static byte[] svg(String inner) {
        return ("<svg " + NS + " xmlns:xlink=\"http://www.w3.org/1999/xlink\" viewBox=\"0 0 10 10\">" + inner + "</svg>").getBytes(StandardCharsets.UTF_8);
    }

    static byte[] png(int width, int height) {
        ByteBuffer b = ByteBuffer.allocate(40);
        b.put(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        b.putInt(13).put(new byte[]{'I', 'H', 'D', 'R'}).putInt(width).putInt(height);
        return b.array();
    }

    @Test
    @DisplayName("un PNG et un SVG ordinaires passent")
    void ordinaryImagesPass() {
        assertThat(LogoValidator.problem("image/png", png(256, 64))).isEmpty();
        assertThat(LogoValidator.problem("image/svg+xml; charset=utf-8",
                svg("<defs><linearGradient id=\"g\"/></defs><rect width=\"10\" height=\"10\" fill=\"url(#g)\" style=\"stroke:#000\"/><use href=\"#g\"/>"))).isEmpty();
    }

    @Test
    @DisplayName("PNG : signature, cotes et taille bornees ; type inconnu refuse")
    void pngAndSizeBounds() {
        assertThat(LogoValidator.problem("image/png", "GIF89a-not-a-png-at-all-............................".getBytes(StandardCharsets.UTF_8))).hasValueSatisfying(p -> assertThat(p).contains("not a PNG"));
        assertThat(LogoValidator.problem("image/png", png(0, 10))).hasValueSatisfying(p -> assertThat(p).contains("pixels"));
        assertThat(LogoValidator.problem("image/png", png(4000, 10))).hasValueSatisfying(p -> assertThat(p).contains("pixels"));
        assertThat(LogoValidator.problem("image/png", new byte[LogoValidator.MAX_BYTES + 1])).hasValueSatisfying(p -> assertThat(p).contains("256 KiB"));
        assertThat(LogoValidator.problem("image/png", new byte[0])).hasValueSatisfying(p -> assertThat(p).contains("empty"));
        assertThat(LogoValidator.problem("image/gif", png(10, 10))).hasValueSatisfying(p -> assertThat(p).contains("image/png or image/svg+xml"));
        assertThat(LogoValidator.problem(null, png(10, 10))).isPresent();
    }

    @ParameterizedTest(name = "SVG refuse : {0}")
    @CsvSource(delimiter = '|', value = {
            "script|<script>alert(1)</script>",
            "gestionnaire onload|<rect onload=\"alert(1)\"/>",
            "gestionnaire onclick en majuscules|<rect ONCLICK=\"alert(1)\"/>",
            "foreignObject|<foreignObject><div xmlns=\"http://www.w3.org/1999/xhtml\">x</div></foreignObject>",
            "iframe|<iframe src=\"https://evil.example\"/>",
            "image externe|<image href=\"https://evil.example/x.png\"/>",
            "href externe|<a href=\"https://evil.example\"><rect/></a>",
            "xlink:href javascript|<use xlink:href=\"javascript:alert(1)\"/>",
            "animate|<animate attributeName=\"href\" to=\"javascript:alert(1)\"/>",
            "style @import|<style>@import url(https://evil.example/x.css);</style>",
            "style url externe|<style>rect{fill:url(https://evil.example/x)}</style>",
            "attribut url externe|<rect fill=\"url('https://evil.example/x')\"/>",
            "javascript: dans un attribut|<rect fill=\"javascript:alert(1)\"/>",
    })
    void hostileSvgIsRefused(String label, String inner) {
        assertThat(LogoValidator.problem("image/svg+xml", svg(inner))).as(label).isPresent();
    }

    @Test
    @DisplayName("SVG : DOCTYPE (entites externes, billion laughs), instruction xml-stylesheet, racine autre, XML mal forme")
    void structuralRefusals() {
        String bomb = "<?xml version=\"1.0\"?><!DOCTYPE svg [<!ENTITY a \"aaaa\"><!ENTITY b \"&a;&a;&a;&a;\">]><svg " + NS + ">&b;</svg>";
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE svg [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><svg " + NS + ">&x;</svg>";
        String sheet = "<?xml version=\"1.0\"?><?xml-stylesheet href=\"https://evil.example/x.css\"?><svg " + NS + "/>";
        assertThat(LogoValidator.problem("image/svg+xml", bomb.getBytes(StandardCharsets.UTF_8))).isPresent();
        assertThat(LogoValidator.problem("image/svg+xml", xxe.getBytes(StandardCharsets.UTF_8))).isPresent();
        assertThat(LogoValidator.problem("image/svg+xml", sheet.getBytes(StandardCharsets.UTF_8))).hasValueSatisfying(p -> assertThat(p).contains("processing"));
        assertThat(LogoValidator.problem("image/svg+xml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"/>".getBytes(StandardCharsets.UTF_8))).hasValueSatisfying(p -> assertThat(p).contains("<svg>"));
        assertThat(LogoValidator.problem("image/svg+xml", "<svg ".getBytes(StandardCharsets.UTF_8))).isPresent();
        assertThat(LogoValidator.problem("image/svg+xml", "<svg viewBox=\"0 0 1 1\"/>".getBytes(StandardCharsets.UTF_8))).as("sans espace de noms SVG").isPresent();
    }

    @Test
    @DisplayName("l'empreinte est un SHA-256 hexadecimal stable")
    void sha256IsStable() {
        Optional<String> none = Optional.empty();
        assertThat(none).isEmpty();
        assertThat(LogoValidator.sha256("abc".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }
}
