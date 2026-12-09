package graal.systems.core.secrets;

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

import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * Le coffre par defaut (ADR 0015) : la valeur chiffree EST la metadonnee.
 *
 * <h2>Chiffrement d'enveloppe et cle racine ROTATIVE (format {@code enc:v2:}, 2026-10-10, ADR 0039)</h2>
 * <ul>
 *   <li><strong>Une cle de donnees par valeur</strong> (DEK, AES-256 tiree au hasard) chiffre le clair :
 *       AES/GCM, IV de 12 octets, etiquette de 128 bits, le nom de la cle de metadonnee en donnee
 *       authentifiee additionnelle (une valeur copiee d'une cle a l'autre ne s'ouvre pas).</li>
 *   <li><strong>La DEK est enveloppee</strong> par la cle du locataire (KEK) : AES/GCM sous
 *       HKDF-SHA256(cle racine, sel {@value #HKDF_SALT_V2}, info {@code tenant:<id>}), l'identifiant du
 *       locataire en donnee authentifiee (une enveloppe d'un locataire ne s'ouvre pas pour un autre).</li>
 *   <li><strong>La cle racine porte un identifiant</strong> ({@code kid} : 8 hexadecimaux de
 *       HMAC-SHA256(racine, {@value #KID_LABEL}), jamais la cle elle-meme), ecrit dans la valeur :
 *       {@code enc:v2:<kid>:<enveloppe>:<chiffre>}. Plusieurs racines peuvent etre connues a la fois : la
 *       COURANTE ({@code GRAAL_SECRETS_SALT_KEY}) scelle tout ce qui s'ecrit, les PRECEDENTES
 *       ({@code GRAAL_SECRETS_PREVIOUS_SALT_KEYS}, separees par des virgules) n'ouvrent que ce qui a
 *       ete scelle avant.</li>
 *   <li><strong>Rotation = re-enveloppement</strong> ({@link #reseal}) : pour une valeur {@code v2}
 *       d'une racine precedente, seule l'enveloppe de la DEK est refaite sous la racine courante — le
 *       chiffre de la donnee n'est pas touche. Une valeur {@code enc:v1:} (format d'avant, cle derivee
 *       directement de la racine) est ouverte puis rescellee en {@code v2}. Quand plus aucune valeur ne
 *       porte l'ancien {@code kid} ({@link #keyIdOf}), la racine precedente se retire de la
 *       configuration.</li>
 * </ul>
 *
 * <h2>Pourquoi HKDF et pas PBKDF2</h2>
 * <p>PBKDF2 est concu pour etirer un mot de passe humain : des dizaines de milliers d'iterations,
 * donc des dizaines de millisecondes. Or le registre ouvre les secrets a CHAQUE lecture de
 * locataire, c'est-a-dire a chaque requete authentifiee (la chaine de securite resout le
 * locataire). La racine est deja un secret de haute entropie genere par la plateforme
 * ({@code openssl rand -hex}) : HKDF, deux HMAC, est le bon outil.</p>
 *
 * <p>Une racine absente, courte ou egale a la sentinelle d'Infisical ne produit ni un chiffrement
 * faible, ni un demarrage silencieux : la garde du constructeur nomme la variable et refuse. Retirer
 * une racine precedente tant que des valeurs la portent les rend illisibles : l'erreur nomme alors le
 * {@code kid} manquant.</p>
 */
public final class EncryptedMetadataTenantSecretStore implements TenantSecretStore {

    /** La variable d'environnement de la racine COURANTE. Contrat : {@code backend/ENV.md} §1. */
    public static final String ENV_VAR = "GRAAL_SECRETS_SALT_KEY";

    /** Les racines PRECEDENTES, separees par des virgules (rotation, ADR 0039). */
    public static final String PREVIOUS_ENV_VAR = "GRAAL_SECRETS_PREVIOUS_SALT_KEYS";

    /** Marque commune a toute valeur scellee par ce magasin. */
    public static final String PREFIX = "enc:";

    /** L'ancien format : cle du locataire derivee directement de la racine, sans identifiant de racine. */
    public static final String PREFIX_V1 = "enc:v1:";

    /** Le format d'enveloppe : {@code enc:v2:<kid>:<enveloppe base64>:<chiffre base64>}. */
    public static final String PREFIX_V2 = "enc:v2:";

    /** En dessous, on refuse : un sel court est un sel devinable. La plateforme en genere 32. */
    public static final int MIN_SALT_LENGTH = 16;

    /** Sentinelle que l'operateur Infisical materialise a la place d'une cle absente (ADR 0005). */
    static final String INFISICAL_NO_VALUE = "<no value>";

    static final String HKDF_SALT = "graal/tenant-secrets/v1";
    static final String HKDF_SALT_V2 = "graal/tenant-secrets/v2";
    static final String KID_LABEL = "graal/tenant-secrets/kid";
    private static final String HMAC = "HmacSHA256";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_LENGTH = 32;

    /** Une racine connue : son identifiant et ses octets. */
    record Root(String kid, byte[] ikm) {
    }

    private final Root current;
    /** Toutes les racines connues par identifiant, la courante comprise. */
    private final java.util.Map<String, Root> roots;
    private final SecureRandom random;

    public EncryptedMetadataTenantSecretStore(String saltKey) {
        this(saltKey, java.util.List.of(), new SecureRandom());
    }

    public EncryptedMetadataTenantSecretStore(String saltKey, java.util.List<String> previousSaltKeys) {
        this(saltKey, previousSaltKeys, new SecureRandom());
    }

    EncryptedMetadataTenantSecretStore(String saltKey, SecureRandom random) {
        this(saltKey, java.util.List.of(), random);
    }

    EncryptedMetadataTenantSecretStore(String saltKey, java.util.List<String> previousSaltKeys, SecureRandom random) {
        requireUsable(saltKey);
        this.current = root(saltKey);
        java.util.Map<String, Root> known = new java.util.LinkedHashMap<>();
        known.put(this.current.kid(), this.current);
        for (String previous : previousSaltKeys == null ? java.util.List.<String>of() : previousSaltKeys) {
            if (previous == null || previous.isBlank()) {
                continue;
            }
            String trimmed = previous.trim();
            if (trimmed.length() < MIN_SALT_LENGTH || INFISICAL_NO_VALUE.equals(trimmed)) {
                throw new IllegalStateException(PREVIOUS_ENV_VAR + " porte une racine inutilisable (absente, sentinelle"
                        + " Infisical ou moins de " + MIN_SALT_LENGTH + " caracteres) : graal-api refuse de demarrer.");
            }
            Root root = root(trimmed);
            if (known.containsKey(root.kid()) && !java.util.Arrays.equals(known.get(root.kid()).ikm(), root.ikm())) {
                throw new IllegalStateException("Deux racines du coffre partagent l'identifiant " + root.kid()
                        + " : en changer une (openssl rand -hex 16).");
            }
            known.putIfAbsent(root.kid(), root);
        }
        this.roots = java.util.Collections.unmodifiableMap(known);
        this.random = random;
    }

    private static Root root(String saltKey) {
        byte[] ikm = saltKey.getBytes(StandardCharsets.UTF_8);
        return new Root(kidOf(ikm), ikm);
    }

    /** L'identifiant d'une racine : 8 hexadecimaux de HMAC-SHA256(racine, KID_LABEL) — jamais la racine. */
    static String kidOf(byte[] ikm) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(ikm, HMAC));
            byte[] digest = mac.doFinal(KID_LABEL.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 4);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 indisponible", e);
        }
    }

    /** L'identifiant de la racine COURANTE (diagnostic, etat de la rotation). */
    public String currentKeyId() {
        return this.current.kid();
    }

    /** Les identifiants des racines connues, la courante d'abord. */
    public java.util.Set<String> knownKeyIds() {
        return this.roots.keySet();
    }

    /**
     * La garde du demarrage. Leve {@link IllegalStateException} avec un message qui nomme la
     * variable et dit quoi faire — c'est ce message qui arrive dans le journal du pod sous
     * « APPLICATION FAILED TO START ».
     */
    public static void requireUsable(String saltKey) {
        if (saltKey == null || saltKey.isBlank()) {
            throw new IllegalStateException(ENV_VAR + " est absent : graal-api refuse de demarrer."
                    + " C'est la cle racine du coffre des locataires (docs/adr/0015) ; la poser dans"
                    + " Infisical, projet graal, dossier /app (backend/ENV.md §1). Pour la changer : la nouvelle ici,"
                    + " l'ancienne dans " + PREVIOUS_ENV_VAR + " le temps de la rotation (ADR 0039).");
        }
        if (INFISICAL_NO_VALUE.equals(saltKey.trim())) {
            throw new IllegalStateException(ENV_VAR + " vaut la sentinelle « " + INFISICAL_NO_VALUE
                    + " » de l'operateur Infisical : la cle n'existe pas dans le coffre. graal-api refuse"
                    + " de demarrer plutot que de chiffrer avec une constante (docs/adr/0005, docs/adr/0015).");
        }
        if (saltKey.length() < MIN_SALT_LENGTH) {
            throw new IllegalStateException(ENV_VAR + " fait " + saltKey.length()
                    + " caracteres, il en faut au moins " + MIN_SALT_LENGTH
                    + " (la plateforme en genere 32 : openssl rand -hex 16). graal-api refuse de demarrer.");
        }
    }

    @Override
    public boolean isSealed(String stored) {
        return stored != null && (stored.startsWith(PREFIX_V1) || stored.startsWith(PREFIX_V2));
    }

    @Override
    public String seal(Tenant tenant, String key, String plaintext) {
        Objects.requireNonNull(plaintext, "plaintext");
        byte[] dek = new byte[KEY_LENGTH];
        this.random.nextBytes(dek);
        try {
            byte[] data = encrypt(dek, aad(key), plaintext.getBytes(StandardCharsets.UTF_8));
            return v2(this.current, tenant, dek, data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Impossible de sceller la metadonnee « " + key + " » du locataire "
                    + tenant.getId(), e);
        } finally {
            Arrays.fill(dek, (byte) 0);
        }
    }

    private String v2(Root root, Tenant tenant, byte[] dek, byte[] data) throws GeneralSecurityException {
        byte[] envelope = encrypt(kekFor(root, tenant), wrapAad(tenant), dek);
        Base64.Encoder base64 = Base64.getEncoder();
        return PREFIX_V2 + root.kid() + ":" + base64.encodeToString(envelope) + ":" + base64.encodeToString(data);
    }

    @Override
    public String open(Tenant tenant, String key, String stored) {
        if (!isSealed(stored)) {
            return stored;
        }
        if (stored.startsWith(PREFIX_V2)) {
            V2 parsed = parseV2(tenant, key, stored);
            byte[] dek = unwrap(tenant, key, parsed);
            try {
                return new String(decrypt(dek, aad(key), parsed.data(), () -> unreadable(tenant, key, null)), StandardCharsets.UTF_8);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Impossible d'ouvrir la metadonnee « " + key + " » du locataire " + tenant.getId(), e);
            } finally {
                Arrays.fill(dek, (byte) 0);
            }
        }
        return openV1(tenant, key, stored);
    }

    /**
     * Vrai si la valeur est scellee par ce magasin SANS l'etre en {@code v2} sous la racine courante :
     * format {@code v1}, ou {@code v2} d'une racine precedente. C'est ce que la rotation reprend.
     */
    @Override
    public boolean needsResealing(String stored) {
        return isSealed(stored) && !(stored.startsWith(PREFIX_V2 + this.current.kid() + ":"));
    }

    /** L'identifiant de racine d'une valeur {@code v2}, {@code v1} pour l'ancien format, {@code null} sinon. */
    @Override
    public String keyIdOf(String stored) {
        if (stored == null) {
            return null;
        }
        if (stored.startsWith(PREFIX_V1)) {
            return "v1";
        }
        if (stored.startsWith(PREFIX_V2)) {
            int end = stored.indexOf(':', PREFIX_V2.length());
            return end < 0 ? null : stored.substring(PREFIX_V2.length(), end);
        }
        return null;
    }

    /**
     * La rotation d'UNE valeur : {@code v2} d'une racine precedente → l'enveloppe de sa DEK est refaite
     * sous la racine courante (le chiffre de la donnee n'est pas touche) ; {@code v1} → ouverte puis
     * rescellee en {@code v2}. Deja a jour, ou non scellee : rendue telle quelle.
     */
    @Override
    public String reseal(Tenant tenant, String key, String stored) {
        if (!needsResealing(stored)) {
            return stored;
        }
        if (stored.startsWith(PREFIX_V1)) {
            return seal(tenant, key, openV1(tenant, key, stored));
        }
        V2 parsed = parseV2(tenant, key, stored);
        byte[] dek = unwrap(tenant, key, parsed);
        try {
            return v2(this.current, tenant, dek, parsed.data());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Impossible de re-envelopper la metadonnee « " + key + " » du locataire "
                    + tenant.getId(), e);
        } finally {
            Arrays.fill(dek, (byte) 0);
        }
    }

    record V2(Root root, byte[] envelope, byte[] data) {
    }

    private V2 parseV2(Tenant tenant, String key, String stored) {
        String[] parts = stored.substring(PREFIX_V2.length()).split(":", -1);
        if (parts.length != 3) {
            throw unreadable(tenant, key, null);
        }
        Root root = this.roots.get(parts[0]);
        if (root == null) {
            throw new IllegalStateException("La metadonnee « " + key + " » du locataire " + tenant.getId()
                    + " est scellee sous la racine " + parts[0] + ", que ce graal-api ne connait pas : la remettre dans "
                    + PREVIOUS_ENV_VAR + " le temps de la rotation (racines connues : " + String.join(", ", this.roots.keySet()) + ").");
        }
        try {
            return new V2(root, Base64.getDecoder().decode(parts[1]), Base64.getDecoder().decode(parts[2]));
        } catch (IllegalArgumentException e) {
            throw unreadable(tenant, key, e);
        }
    }

    private byte[] unwrap(Tenant tenant, String key, V2 parsed) {
        try {
            return decrypt(kekFor(parsed.root(), tenant), wrapAad(tenant), parsed.envelope(), () -> unreadable(tenant, key, null));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Impossible d'ouvrir l'enveloppe de « " + key + " » du locataire " + tenant.getId(), e);
        }
    }

    /** L'ancien format : cle du locataire derivee directement de la racine (courante, puis precedentes). */
    private String openV1(Tenant tenant, String key, String stored) {
        byte[] in;
        try {
            in = Base64.getDecoder().decode(stored.substring(PREFIX_V1.length()));
        } catch (IllegalArgumentException e) {
            throw unreadable(tenant, key, e);
        }
        if (in.length < IV_LENGTH + TAG_BITS / 8) {
            throw unreadable(tenant, key, null);
        }
        for (Root root : this.roots.values()) {
            try {
                Cipher cipher = Cipher.getInstance(CIPHER);
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyForV1(root, tenant), "AES"),
                        new GCMParameterSpec(TAG_BITS, Arrays.copyOfRange(in, 0, IV_LENGTH)));
                cipher.updateAAD(aad(key));
                return new String(cipher.doFinal(in, IV_LENGTH, in.length - IV_LENGTH), StandardCharsets.UTF_8);
            } catch (AEADBadTagException e) {
                // une autre racine, peut-etre
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Impossible d'ouvrir la metadonnee « " + key + " » du locataire "
                        + tenant.getId(), e);
            }
        }
        throw unreadable(tenant, key, null);
    }

    private byte[] encrypt(byte[] key, byte[] aad, byte[] clear) throws GeneralSecurityException {
        byte[] iv = new byte[IV_LENGTH];
        this.random.nextBytes(iv);
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(aad);
        byte[] sealed = cipher.doFinal(clear);
        byte[] out = new byte[IV_LENGTH + sealed.length];
        System.arraycopy(iv, 0, out, 0, IV_LENGTH);
        System.arraycopy(sealed, 0, out, IV_LENGTH, sealed.length);
        return out;
    }

    private static byte[] decrypt(byte[] key, byte[] aad, byte[] in, java.util.function.Supplier<IllegalStateException> unreadable)
            throws GeneralSecurityException {
        // IV + etiquette, sans octet de chiffre : c'est la valeur VIDE, legitime (un mot de passe vide
        // d'une base en « trust », 2026-10-15). Avec « <= », elle se scellait et ne s'ouvrait plus.
        if (in.length < IV_LENGTH + TAG_BITS / 8) {
            throw unreadable.get();
        }
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, Arrays.copyOfRange(in, 0, IV_LENGTH)));
            cipher.updateAAD(aad);
            return cipher.doFinal(in, IV_LENGTH, in.length - IV_LENGTH);
        } catch (AEADBadTagException e) {
            throw unreadable.get();
        }
    }

    private static IllegalStateException unreadable(Tenant tenant, String key, Exception cause) {
        return new IllegalStateException("La metadonnee « " + key + " » du locataire " + tenant.getId()
                + " ne se dechiffre pas : la racine du coffre (" + ENV_VAR + ", " + PREVIOUS_ENV_VAR + ") a change sans"
                + " rotation, ou la valeur a ete copiee d'un autre locataire ou d'une autre cle (ADR 0015, ADR 0039).", cause);
    }

    private static byte[] wrapAad(Tenant tenant) {
        return ("graal/dek/v2|tenant:" + Objects.requireNonNull(tenant.getId(), "tenant.id")).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] aad(String key) {
        return Objects.requireNonNull(key, "key").getBytes(StandardCharsets.UTF_8);
    }

    /** La cle AES-256 du locataire au format v1 (racine courante) : HKDF(sel v1, info = {@code tenant:<id>}). */
    byte[] keyFor(Tenant tenant) {
        return keyForV1(this.current, tenant);
    }

    private static byte[] keyForV1(Root root, Tenant tenant) {
        String tenantId = Objects.requireNonNull(tenant.getId(), "tenant.id");
        return hkdfSha256(root.ikm(), HKDF_SALT.getBytes(StandardCharsets.UTF_8),
                ("tenant:" + tenantId).getBytes(StandardCharsets.UTF_8), KEY_LENGTH);
    }

    /** La KEK du locataire sous une racine : HKDF(sel v2, info = {@code tenant:<id>}). */
    private static byte[] kekFor(Root root, Tenant tenant) {
        String tenantId = Objects.requireNonNull(tenant.getId(), "tenant.id");
        return hkdfSha256(root.ikm(), HKDF_SALT_V2.getBytes(StandardCharsets.UTF_8),
                ("tenant:" + tenantId).getBytes(StandardCharsets.UTF_8), KEY_LENGTH);
    }

    /** Scelle au format v1 (tests de compatibilite et de rotation seulement). */
    String sealV1(Tenant tenant, String key, String plaintext) {
        try {
            return PREFIX_V1 + Base64.getEncoder().encodeToString(encrypt(keyFor(tenant), aad(key), plaintext.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * HKDF-SHA256, RFC 5869 : extract (HMAC(sel, IKM) → PRK) puis expand
     * (T(i) = HMAC(PRK, T(i-1) || info || i)). Ecrit ici plutot que pris d'une bibliotheque : le
     * JDK n'offre l'API {@code javax.crypto.KDF} que depuis peu et sous condition, et vingt lignes
     * verifiees par le vecteur de test de la RFC valent mieux qu'une dependance.
     */
    static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(salt, HMAC));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, HMAC));
            byte[] okm = new byte[length];
            byte[] block = new byte[0];
            int written = 0;
            for (byte counter = 1; written < length; counter++) {
                mac.update(block);
                mac.update(info);
                mac.update(counter);
                block = mac.doFinal();
                int n = Math.min(block.length, length - written);
                System.arraycopy(block, 0, okm, written, n);
                written += n;
            }
            return okm;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HKDF-SHA256 indisponible", e);
        }
    }
}
