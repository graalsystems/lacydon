package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERGeneralString;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.DERTaggedObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lot KG2c : l'enveloppe DER {@code KDC-PROXY-MESSAGE} (MS-KKDCP §2.2.2), seule structure que graal-api décode. Encodée par
 * BouncyCastle (un encodeur DER indépendant du nôtre), puis les défauts un par un : enveloppe mal formée, trop longue,
 * realm absent ou hors règle, longueur TCP incohérente, octets en trop, BER au lieu de DER, message Kerberos qui n'est ni un
 * AS-REQ ni un TGS-REQ.
 */
class KdcProxyMessageTest {

    private static final String REALM = "ACME.GRAAL";
    /** A fake AS-REQ: opaque bytes, never decoded (an APPLICATION 10 tag, like a real one, but it does not matter). */
    private static final byte[] AS_REQ = HexFormat.of().parseHex("6a81a5" + "30".repeat(165) + "aabbcc");

    private static byte[] bouncyCastle(byte[] kerbMessage, String realm, Long hint) throws Exception {
        ASN1EncodableVector v = new ASN1EncodableVector();
        v.add(new DERTaggedObject(true, 0, new DEROctetString(kerbMessage)));
        if (realm != null) {
            v.add(new DERTaggedObject(true, 1, new DERGeneralString(realm)));
        }
        if (hint != null) {
            v.add(new DERTaggedObject(true, 2, new ASN1Integer(hint)));
        }
        return new DERSequence(v).getEncoded("DER");
    }

    @Test
    @DisplayName("un message de BouncyCastle (kerb-message + target-domain + dclocator-hint) : décodé, le message Kerberos rendu tel quel, préfixe compris")
    void decodesWhatBouncyCastleEncodes() throws Exception {
        byte[] framed = KdcProxyMessage.frame(AS_REQ);
        KdcProxyMessage.Request request = KdcProxyMessage.decode(bouncyCastle(framed, REALM, 7L));
        assertThat(request.framed()).isEqualTo(framed);
        assertThat(request.targetDomain()).isEqualTo(REALM);
        assertThat(KdcProxyMessage.decode(bouncyCastle(framed, REALM, null))).isEqualTo(request);
        // Our own encoder gives the same bytes as BouncyCastle's.
        assertThat(KdcProxyMessage.encodeRequest(framed, REALM)).isEqualTo(bouncyCastle(framed, REALM, null));
    }

    @Test
    @DisplayName("la réponse : SEQUENCE { [0] OCTET STRING } en DER, relue à l'identique ; une réponse mal cadrée est refusée")
    void encodesTheReply() throws Exception {
        byte[] reply = KdcProxyMessage.frame(new byte[300]);
        byte[] der = KdcProxyMessage.encodeReply(reply);
        ASN1EncodableVector v = new ASN1EncodableVector();
        v.add(new DERTaggedObject(true, 0, new DEROctetString(reply)));
        assertThat(der).isEqualTo(new DERSequence(v).getEncoded("DER"));
        assertThat(KdcProxyMessage.decodeReply(der)).isEqualTo(reply);
        byte[] lying = reply.clone();
        lying[3] = 1;
        assertThatThrownBy(() -> KdcProxyMessage.encodeReply(lying)).isInstanceOf(KdcProxyMessage.Invalid.class);
        assertThatThrownBy(() -> KdcProxyMessage.encodeReply(KdcProxyMessage.frame(new byte[KdcProxyMessage.MAX_REPLY])))
                .isInstanceOf(KdcProxyMessage.Invalid.class).hasMessageContaining("longer");
    }

    @Test
    @DisplayName("longueur TCP incohérente : trop courte, trop longue, bit réservé, message vide — refus nommé")
    void tcpLengthMustMatch() throws Exception {
        byte[] framed = KdcProxyMessage.frame(AS_REQ);
        byte[] shorter = framed.clone();
        shorter[3]--;
        assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(shorter, REALM, null)))
                .isInstanceOf(KdcProxyMessage.Invalid.class).hasMessageContaining("TCP length");
        byte[] longer = framed.clone();
        longer[3]++;
        assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(longer, REALM, null))).hasMessageContaining("TCP length");
        byte[] reserved = framed.clone();
        reserved[0] = (byte) 0x80;
        assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(reserved, REALM, null))).hasMessageContaining("reserved high bit");
        assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(new byte[]{0, 0, 0, 0}, REALM, null))).hasMessageContaining("shorter");
        assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(AS_REQ, REALM, null))).hasMessageContaining("TCP length");
    }

    @Test
    @DisplayName("2026-11-27 : seuls un AS-REQ (0x6a) et un TGS-REQ (0x6c) sont relayés — tout autre message (AP-REQ, KRB-ERROR, AS-REP, octet nul…), que krb5kdc couperait sans réponse, est refusé avec l'enveloppe, sans en citer un octet")
    void onlyAsReqAndTgsReq() throws Exception {
        byte[] tgsReq = AS_REQ.clone();
        tgsReq[0] = 0x6c;
        assertThat(KdcProxyMessage.decode(bouncyCastle(KdcProxyMessage.frame(tgsReq), REALM, null)).framed()).isEqualTo(KdcProxyMessage.frame(tgsReq));
        assertThat(KdcProxyMessage.decode(bouncyCastle(KdcProxyMessage.frame(AS_REQ), REALM, null)).framed()).isEqualTo(KdcProxyMessage.frame(AS_REQ));
        // AP-REQ [14], AS-REP [11], TGS-REP [13], KRB-ERROR [30], a SEQUENCE, a null octet, [APPLICATION 10] primitive, 0xea, 0xff.
        for (int first : new int[]{0x6e, 0x6b, 0x6d, 0x7e, 0x30, 0x00, 0x4a, 0xea, 0xff}) {
            byte[] other = AS_REQ.clone();
            other[0] = (byte) first;
            assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(KdcProxyMessage.frame(other), REALM, null)))
                    .as("premier octet 0x%02x", first)
                    .isInstanceOf(KdcProxyMessage.Invalid.class)
                    .hasMessage("kerb-message is neither an AS-REQ [APPLICATION 10] nor a TGS-REQ [APPLICATION 12]");
        }
        // Checked with the envelope: refused even without target-domain (no lookup either way).
        byte[] apReq = AS_REQ.clone();
        apReq[0] = 0x6e;
        assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(KdcProxyMessage.frame(apReq), null, null))).hasMessageContaining("neither an AS-REQ");
        // The reply side is not concerned: a KRB-ERROR from the KDC is relayed as is.
        byte[] krbError = KdcProxyMessage.frame(new byte[]{0x7e, 0x03, 0x02, 0x01, 0x05});
        assertThat(KdcProxyMessage.decodeReply(KdcProxyMessage.encodeReply(krbError))).isEqualTo(krbError);
    }

    @Test
    @DisplayName("realm : absent → refus ; hors règle (minuscules, caractère non ASCII) → refus, avant toute recherche")
    void targetDomain() throws Exception {
        byte[] framed = KdcProxyMessage.frame(AS_REQ);
        assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(framed, null, null))).hasMessageContaining("target-domain is required");
        assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(framed, "acme.graal", null))).hasMessageContaining("not a realm");
        assertThatThrownBy(() -> KdcProxyMessage.decode(bouncyCastle(framed, "ACME GRAAL", null))).hasMessageContaining("not a realm");
        // A realm as an OCTET STRING instead of a GeneralString.
        ASN1EncodableVector v = new ASN1EncodableVector();
        v.add(new DERTaggedObject(true, 0, new DEROctetString(framed)));
        v.add(new DERTaggedObject(true, 1, new DEROctetString(REALM.getBytes(StandardCharsets.US_ASCII))));
        byte[] wrongType = new DERSequence(v).getEncoded("DER");
        assertThatThrownBy(() -> KdcProxyMessage.decode(wrongType)).hasMessageContaining("GeneralString");
    }

    @Test
    @DisplayName("trop long : plus de 32 Kio refusé sans être lu")
    void tooLong() {
        byte[] huge = new byte[KdcProxyMessage.MAX_REQUEST + 1];
        huge[0] = 0x30;
        assertThatThrownBy(() -> KdcProxyMessage.decode(huge)).hasMessageContaining("longer than " + KdcProxyMessage.MAX_REQUEST);
        // The largest kerb-message that still fits in 32 KiB with its envelope is accepted.
        byte[] largest = new byte[KdcProxyMessage.MAX_REQUEST - 4 - 30];
        largest[0] = 0x6a;
        byte[] fits = KdcProxyMessage.frame(largest);
        assertThat(KdcProxyMessage.decode(KdcProxyMessage.encodeRequest(fits, REALM)).framed()).hasSize(fits.length);
    }

    @Test
    @DisplayName("enveloppe mal formée : vide, pas une SEQUENCE, tronquée, octets en trop, longueur indéfinie (BER), longueur non minimale, champ inconnu, ordre faux")
    void malformed() throws Exception {
        byte[] framed = KdcProxyMessage.frame(AS_REQ);
        byte[] good = bouncyCastle(framed, REALM, null);
        assertThatThrownBy(() -> KdcProxyMessage.decode(new byte[0])).hasMessageContaining("empty");
        assertThatThrownBy(() -> KdcProxyMessage.decode(AS_REQ)).hasMessageContaining("not a SEQUENCE");
        assertThatThrownBy(() -> KdcProxyMessage.decode(Arrays.copyOf(good, good.length - 1))).hasMessageContaining("beyond the end");
        byte[] trailing = Arrays.copyOf(good, good.length + 1);
        assertThatThrownBy(() -> KdcProxyMessage.decode(trailing)).hasMessageContaining("bytes after");
        // BER indefinite length on the outer SEQUENCE.
        ByteArrayOutputStream ber = new ByteArrayOutputStream();
        ber.write(0x30);
        ber.write(0x80);
        int header = good[1] == (byte) 0x82 ? 4 : good[1] == (byte) 0x81 ? 3 : 2;
        ber.write(good, header, good.length - header);
        ber.write(0);
        ber.write(0);
        assertThatThrownBy(() -> KdcProxyMessage.decode(ber.toByteArray())).hasMessageContaining("indefinite");
        // A length of 5 written on two octets (0x81 0x05): not minimal.
        byte[] notMinimal = {0x30, (byte) 0x81, 0x05, (byte) 0xA0, 0x03, 0x04, 0x01, 0x00};
        assertThatThrownBy(() -> KdcProxyMessage.decode(notMinimal)).hasMessageContaining("not minimal");
        // A field [3].
        ASN1EncodableVector v = new ASN1EncodableVector();
        v.add(new DERTaggedObject(true, 0, new DEROctetString(framed)));
        v.add(new DERTaggedObject(true, 1, new DERGeneralString(REALM)));
        v.add(new DERTaggedObject(true, 3, new ASN1Integer(1)));
        byte[] unknown = new DERSequence(v).getEncoded("DER");
        assertThatThrownBy(() -> KdcProxyMessage.decode(unknown)).hasMessageContaining("unexpected field");
        // target-domain before kerb-message.
        ASN1EncodableVector w = new ASN1EncodableVector();
        w.add(new DERTaggedObject(true, 1, new DERGeneralString(REALM)));
        w.add(new DERTaggedObject(true, 0, new DEROctetString(framed)));
        byte[] order = new DERSequence(w).getEncoded("DER");
        assertThatThrownBy(() -> KdcProxyMessage.decode(order)).hasMessageContaining("kerb-message [0] is missing");
        // Two OCTET STRINGs in [0].
        ASN1EncodableVector two = new ASN1EncodableVector();
        two.add(new DEROctetString(framed));
        two.add(new DEROctetString(framed));
        ASN1EncodableVector x = new ASN1EncodableVector();
        x.add(new DERTaggedObject(false, 0, new DERSequence(two)));
        byte[] doubled = new DERSequence(x).getEncoded("DER");
        assertThatThrownBy(() -> KdcProxyMessage.decode(doubled)).isInstanceOf(KdcProxyMessage.Invalid.class);
        // The message of a refusal never carries the bytes of the request.
        try {
            KdcProxyMessage.decode(bouncyCastle(framed, "lower.case", null));
        } catch (KdcProxyMessage.Invalid e) {
            assertThat(e.getMessage()).doesNotContain("lower.case");
        }
    }
}
