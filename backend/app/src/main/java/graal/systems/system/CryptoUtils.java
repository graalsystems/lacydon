package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.bouncycastle.asn1.ASN1InputStream;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.ECGenParameterSpec;

public class CryptoUtils {

    public static String PRIVATE_HEADER = "-----BEGIN PRIVATE KEY-----\n";
    public static String PRIVATE_FOOTER = "\n-----END PRIVATE KEY-----\n";
    public static String PUBLIC_HEADER = "-----BEGIN PUBLIC KEY-----\n";
    public static String PUBLIC_FOOTER = "\n-----END PUBLIC KEY-----\n";

    public static final String PKCS_12 = "PKCS12";
    public static final String TENANT_ID_IDENTIFIER = "2.5.4.97"; // organizationIdentifier
    public static final String ENROLLMENT_ID_IDENTIFIER = "2.5.4.45"; // uniqueIdentifier
    public static final String ENDPOINT_URL_IDENTIFIER = "2.5.4.87"; // url
    public static final String BC_PROVIDER = "BC";
    /**
     * Une instance PRIVÉE du vrai BouncyCastle, jamais inscrite au registre global, pour ce qui lit
     * une donnée d'un appareil (PKCS#12 de la route publique, signatures). Le nom « BC » du registre
     * n'est pas fiable : le pilote Snowflake y inscrit sa copie ombrée s'il passe le premier, et
     * cette copie lit {@code net.snowflake.client.jdbc.internal.org.bouncycastle.pkcs12.max_it_count}
     * au lieu de {@code org.bouncycastle.pkcs12.max_it_count} — le plafond d'itérations sautait.
     */
    public static final Provider BOUNCY_CASTLE = new BouncyCastleProvider();
    /**
     * Le fournisseur PKCS#12 du JDK, pour les magasins que la PLATEFORME écrit et relit (certificat
     * d'enrôlement en base et dans la réponse de POST /enrollments) : 10 000 itérations, là où
     * BouncyCastle 1.86 en écrit 600 000. Le magasin posté sur la route PUBLIQUE est lu par
     * BouncyCastle, sous le plafond {@code org.bouncycastle.pkcs12.max_it_count} (ADR 0027).
     */
    public static final String PLATFORM_PKCS12_PROVIDER = "SUN";
    public static final String CERTIFICATE_NAME = "device";

    public static final char[] KEYSTORE_PASSWORD = "".toCharArray();

    public static final String ALGORITHM = "ECDSA";
    public static final String EC_GENERATION = "prime256v1";
    public static final String SIGNATURE_ALGORITHM = "SHA256withECDSA";

    public static KeyPairGenerator getKeyPairGenerator(SecureRandom random) throws NoSuchAlgorithmException, NoSuchProviderException, InvalidAlgorithmParameterException {
        KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance(ALGORITHM, BC_PROVIDER);
        ECGenParameterSpec ecGenParameterSpec = new ECGenParameterSpec(EC_GENERATION);
        keyPairGenerator.initialize(ecGenParameterSpec, random);
        return keyPairGenerator;
    }

    public static Signature getSignatureVerifier(Device device) throws NoSuchAlgorithmException, NoSuchProviderException, InvalidKeyException, SignatureException {
        String deviceId = device.getId();

        PublicKey publicKey = device.getPublicKey();

        Signature signatureVerifier = Signature.getInstance(CryptoUtils.SIGNATURE_ALGORITHM, CryptoUtils.BOUNCY_CASTLE);
        signatureVerifier.initVerify(publicKey);
        signatureVerifier.update((deviceId+"\n").getBytes(StandardCharsets.UTF_8));
        return signatureVerifier;
    }

    public static ASN1Primitive toDERObject(byte[] data) throws IOException {
        ByteArrayInputStream inStream = new ByteArrayInputStream(data);
        ASN1InputStream DIS = new ASN1InputStream(inStream);
        ASN1Primitive derObject = DIS.readObject();
        if (derObject instanceof DEROctetString) {
            DEROctetString derOctetString = (DEROctetString) derObject;
            derObject = toDERObject(derOctetString.getOctets());

        }
        return derObject;
    }

}
