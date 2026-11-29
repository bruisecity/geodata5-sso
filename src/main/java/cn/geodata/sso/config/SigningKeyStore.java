package cn.geodata.sso.config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Persistent RSA signing keys for the authorization server (P0-5 fix, quality review 2026-11-29).
 *
 * <p>The skeleton generated a fresh key pair and a random {@code kid} on every boot. That invalidates
 * every outstanding access token and id_token at each restart (downstream resource servers answer 401)
 * and breaks the "JWKS is a contract" property of architecture 4.2 - the code comment even admitted it.
 *
 * <p>Two sources, in order:
 *
 * <ol>
 *   <li>{@code sso.jwt.signing-key-path} - a PKCS#8 PEM file (mounted secret / Kubernetes secret).</li>
 *   <li>{@code sso_signing_key} table - PKCS#8 base64 plus the public key, created once on first
 *       boot and reused thereafter. Survives restarts and (with a real database) redeploys.</li>
 * </ol>
 *
 * <p>The {@code kid} is the base64url SHA-256 fingerprint of the public key, not a random UUID: the
 * same key always reports the same {@code kid}, so a restart cannot silently change the JWKS contract
 * even if the key material is re-imported from somewhere else.
 *
 * <p>Rotation: several non-retired rows can coexist. All of them are published in JWKS (so tokens
 * signed with the previous key still verify) while the newest one is used for signing. Retire a key
 * with {@code update sso_signing_key set active = false where kid = ?} once its tokens have expired.
 */
@Component
public class SigningKeyStore {

    private static final Logger log = LoggerFactory.getLogger(SigningKeyStore.class);

    private static final String ALGORITHM = "RS256";

    private static final int KEY_SIZE = 2048;

    private final JdbcTemplate jdbc;

    private final SsoProperties props;

    public SigningKeyStore(JdbcTemplate jdbc, SsoProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    /** A stored key plus the fingerprint-derived identifier published as JWKS {@code kid}. */
    public record StoredKey(String kid, KeyPair keyPair) {
    }

    /**
     * All usable keys, newest first. The first element is the signing key; the rest are published for
     * verification only (rotation grace period).
     */
    public List<StoredKey> loadOrCreateKeys() {
        String pemPath = props.getJwt().getSigningKeyPath();
        if (pemPath != null && !pemPath.isBlank()) {
            StoredKey fromFile = readPemFile(pemPath);
            log.info("JWK signing key loaded from file {} (kid={})", pemPath, fromFile.kid());
            return List.of(fromFile);
        }

        List<StoredKey> stored = readStoredKeys();
        if (!stored.isEmpty()) {
            log.info("JWK signing key loaded from sso_signing_key (kid={}, published={})",
                    stored.get(0).kid(), stored.size());
            return stored;
        }

        StoredKey created = generateAndPersist();
        log.info("JWK signing key generated and persisted on first boot (kid={})", created.kid());
        return List.of(created);
    }

    private List<StoredKey> readStoredKeys() {
        List<StoredKey> keys = new ArrayList<>();
        try {
            jdbc.query("select kid, private_key_pkcs8 from sso_signing_key where active = true "
                            + "order by created_at desc",
                    rs -> {
                        String kid = rs.getString("kid");
                        String pkcs8 = rs.getString("private_key_pkcs8");
                        keys.add(new StoredKey(kid, keyPairFromPkcs8(pkcs8)));
                    });
        } catch (RuntimeException ex) {
            // Table missing (migration not applied yet): fall back to a fresh key rather than failing
            // to boot. The startup log line makes this visible.
            log.warn("sso_signing_key not readable ({}); a new key will be generated for this boot. "
                    + "Apply src/main/resources/db/schema.sql to get a stable kid.", ex.getMessage());
            return List.of();
        }
        return keys;
    }

    private StoredKey generateAndPersist() {
        KeyPair pair = generateRsaKeyPair();
        String pkcs8 = Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded());
        String x509 = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        String kid = fingerprint((RSAPublicKey) pair.getPublic());
        try {
            jdbc.update("insert into sso_signing_key (kid, algorithm, private_key_pkcs8, public_key_x509, active) "
                            + "values (?, ?, ?, ?, true)",
                    kid, ALGORITHM, pkcs8, x509);
        } catch (RuntimeException ex) {
            log.warn("could not persist the new signing key ({}); tokens issued in this boot will not "
                    + "verify after a restart", ex.getMessage());
        }
        return new StoredKey(kid, pair);
    }

    private StoredKey readPemFile(String path) {
        try {
            String pem = Files.readString(Path.of(path), StandardCharsets.UTF_8);
            String base64 = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
            byte[] der = Base64.getDecoder().decode(base64);
            KeyPair pair = keyPairFromPkcs8(der);
            return new StoredKey(fingerprint((RSAPublicKey) pair.getPublic()), pair);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to read signing key PEM from " + path, ex);
        }
    }

    private static KeyPair keyPairFromPkcs8(String base64) {
        return keyPairFromPkcs8(Base64.getDecoder().decode(base64));
    }

    private static KeyPair keyPairFromPkcs8(byte[] der) {
        try {
            KeyFactory factory = KeyFactory.getInstance("RSA");
            RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey) factory.generatePrivate(new PKCS8EncodedKeySpec(der));
            RSAPublicKey publicKey = (RSAPublicKey) factory.generatePublic(
                    new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
            return new KeyPair(publicKey, privateKey);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to decode the stored RSA key", ex);
        }
    }

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(KEY_SIZE);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to generate RSA key pair", ex);
        }
    }

    /**
     * Deterministic {@code kid}: base64url of the first 16 bytes of SHA-256 over the DER public key.
     * Stable for the same key material, so a restart (or a re-import) cannot change the JWKS contract.
     */
    public static String fingerprint(RSAPublicKey key) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha256.digest(key.getEncoded());
            byte[] head = new byte[16];
            System.arraycopy(digest, 0, head, 0, head.length);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(head);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to compute key fingerprint", ex);
        }
    }
}
