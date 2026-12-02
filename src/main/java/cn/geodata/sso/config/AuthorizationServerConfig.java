package cn.geodata.sso.config;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization.OAuth2AuthorizationServerConfigurer;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.client.JdbcRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;

/**
 * Spring Authorization Server wiring.
 *
 * <p>Auto-configuration backs off when the application declares a {@code SecurityFilterChain}, so
 * every collaborator (repository, authorization service, settings, JWK source, token customizer) is
 * registered explicitly. Doing it here rather than relying on defaults also makes the
 * "public client must use PKCE" rule (architecture 10.1) a visible, reviewable line of code.
 *
 * <p>Token lifetimes follow architecture 4.1: user access token 15 minutes, service access token
 * 10 minutes, refresh 30 days - expressed as token settings on each client so a stricter client can
 * be dialled in later without touching code.
 */
@Configuration
public class AuthorizationServerConfig {

    @Bean
    public RegisteredClientRepository registeredClientRepository(JdbcTemplate jdbc) {
        // SAS 7.1.3 ships both Jackson2 and Jackson3 row mappers and selects one at runtime, so this
        // works under Boot 4.x's Jackson 3 without extra configuration.
        return new JdbcRegisteredClientRepository(jdbc);
    }

    /**
     * Authorization store, with a Jackson 3 mapper that is allowed to deserialize our own principal.
     *
     * <p>Found while running the P0-1 HTTP test (quality review follow-up, 2026-11-29): the stock
     * mapper builds its {@code JsonMapper} from {@code SecurityJacksonModules.getModules(classLoader)}
     * only, so the polymorphic type validator is never told about the application's principal class.
     * SAS persists the authenticated {@code Principal} inside the authorization attributes, so the
     * code exchange died with
     * {@code Could not resolve type id 'cn.geodata.sso.user.CasUserPrincipal' ... PolymorphicTypeValidator denied}
     * - a 500 on {@code /oauth2/token} that the review never reached because it stopped at the earlier
     * {@code user_code_value} SQL error.
     *
     * <p>{@code SecurityJacksonModules.getModules(loader, validatorBuilder)} lets each security module
     * register its own whitelist entries into the builder.
     *
     * <p><strong>P2-4 narrowing (deploy gate 4, 2026-11-30).</strong> The first version of this
     * method added {@code allowIfSubType("cn.geodata.sso.")}, {@code "java.util."} and
     * {@code "java.lang."} as name prefixes. {@code allowIfSubType(String)} compares with
     * {@code String.startsWith}, so those three entries allow-listed every class in the application
     * package plus the whole of {@code java.util} and {@code java.lang} - a gadget-class surface
     * that is orders of magnitude wider than what the authorization store actually needs. The
     * reachable gadget chain is a real cache poisoning vector: the blob is attacker-influenceable
     * only through a compromised database account, but a failed deserialization there is a 500 on the
     * token endpoint for every client.
     *
     * <p>What is actually required was read off the persisted blobs rather than guessed: after a
     * full code flow plus a {@code client_credentials} call, the type ids in
     * {@code oauth2_authorization} were {@code java.util.Collections$UnmodifiableMap} /
     * {@code $UnmodifiableSet} / {@code $UnmodifiableRandomAccessList} / {@code $SingletonList},
     * {@code java.util.ArrayList}, {@code java.util.LinkedHashMap}, {@code java.util.LinkedHashSet},
     * {@code java.util.ImmutableCollections$List12}, {@code java.net.URL}, {@code java.time.Instant},
     * {@code OAuth2AuthorizationRequest}, {@code UsernamePasswordAuthenticationToken},
     * {@code SimpleGrantedAuthority}, {@code WebAuthenticationDetails} and
     * {@code cn.geodata.sso.user.CasUserPrincipal}. Everything except the last one and
     * {@code ImmutableCollections$*} is registered by Spring's own modules through the builder
     * passed in here; those two are what this method has to add, and it adds exactly them:
     * the principal class by identity and the JDK immutable-collection family by an anchored name
     * pattern that cannot match any other package.
     */
    static tools.jackson.databind.json.JsonMapper authorizationJsonMapper() {
        var validatorBuilder = tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator.builder()
                // The only application type the store round-trips: the authenticated principal.
                .allowIfSubType(cn.geodata.sso.user.CasUserPrincipal.class)
                // java.util.ImmutableCollections$List12 et al. are emitted by the JDK for
                // List.of(...) / Set.of(...) and are not in Spring's allow-list. The Pattern
                // overload is a FULL match (BasicPolymorphicTypeValidator Builder$5 runs
                // Pattern.matcher(name).matches()), so the anchored pattern covers the whole
                // ImmutableCollections family and nothing else. NOTE: the String overload is a
                // startsWith PREFIX match and the regex would never match there - a mistake caught
                // by the P2 tests, not by reading.
                .allowIfSubType(java.util.regex.Pattern
                        .compile("java\\.util\\.ImmutableCollections\\$.*"));
        var modules = org.springframework.security.jackson.SecurityJacksonModules.getModules(
                AuthorizationServerConfig.class.getClassLoader(), validatorBuilder);
        return tools.jackson.databind.json.JsonMapper.builder()
                .addModules(modules)
                .polymorphicTypeValidator(validatorBuilder.build())
                .build();
    }

    @Bean
    public OAuth2AuthorizationService authorizationService(JdbcTemplate jdbc,
                                                           RegisteredClientRepository clients) {
        JdbcOAuth2AuthorizationService service = new JdbcOAuth2AuthorizationService(jdbc, clients);
        service.setAuthorizationRowMapper(new JdbcOAuth2AuthorizationService
                .JsonMapperOAuth2AuthorizationRowMapper(clients, authorizationJsonMapper()));
        return service;
    }

    @Bean
    public OAuth2AuthorizationConsentService authorizationConsentService(
            JdbcTemplate jdbc, RegisteredClientRepository clients) {
        return new JdbcOAuth2AuthorizationConsentService(jdbc, clients);
    }

    @Bean
    public AuthorizationServerSettings authorizationServerSettings(SsoProperties props) {
        return AuthorizationServerSettings.builder()
                .issuer(props.getIssuer())
                .build();
    }

    /**
     * RS256 signing key, loaded from durable storage (P0-5 fix, quality review 2026-11-29).
     *
     * <p>The skeleton generated a fresh key pair with a random {@code kid} at each startup, so every
     * restart invalidated all outstanding tokens and broke the "issuer/JWKS is a contract" property
     * of architecture 4.2. {@link SigningKeyStore} now reads the key from a PKCS#8 PEM file
     * ({@code sso.jwt.signing-key-path}) or from the {@code sso_signing_key} table, creating it once
     * on first boot; the {@code kid} is a fingerprint of the public key, so it is stable even if the
     * same material is re-imported.
     *
     * <p>Every active row that survived a rotation is published as well: tokens signed with the
     * previous key keep verifying while the newest key signs.
     */
    @Bean
    public JWKSource<SecurityContext> jwkSource(SigningKeyStore keyStore) {
        java.util.List<RSAKey> keys = new java.util.ArrayList<>();
        java.util.List<SigningKeyStore.StoredKey> stored = keyStore.loadOrCreateKeys();
        for (int i = 0; i < stored.size(); i++) {
            SigningKeyStore.StoredKey k = stored.get(i);
            RSAKey.Builder builder = new RSAKey.Builder((RSAPublicKey) k.keyPair().getPublic())
                    .keyID(k.kid());
            if (i == 0) {
                // Only the newest key signs; the others are verification-only.
                builder.privateKey((RSAPrivateKey) k.keyPair().getPrivate());
            }
            keys.add(builder.build());
        }
        return new ImmutableJWKSet<>(new JWKSet(java.util.List.copyOf(keys)));
    }

    /** Exposes the configurer as a bean so the security chain can consume its endpoint matcher. */
    @Bean
    public OAuth2AuthorizationServerConfigurer authorizationServerConfigurer() {
        return new OAuth2AuthorizationServerConfigurer();
    }

    /**
     * Builds a registered client from a seed definition.
     *
     * <p>PKCE: public clients get {@code requireProofKey(true)} and no secret. Confidential clients
     * get {@code client_secret_basic} only by default - see {@link #buildClient(SsoProperties.Bootstrap.SeedClient,
     * org.springframework.security.crypto.password.PasswordEncoder, boolean)} for why
     * {@code client_secret_post} is opt-in (P2-2).
     */
    public static RegisteredClient buildClient(SsoProperties.Bootstrap.SeedClient seed) {
        return buildClient(seed, null, false);
    }

    /**
     * Same, hashing the client secret with the application {@code PasswordEncoder}.
     *
     * <p>P0-2 fix (quality review 2026-11-29): the secret used to be stored as
     * {@code {noop}<plaintext>}. Spring Authorization Server takes the {@code PasswordEncoder} bean
     * from the context and uses it instead of its own delegating encoder; with the bare
     * {@code BCryptPasswordEncoder} that bean used to be, a {@code {noop}} value could never match,
     * so every confidential client got {@code 401 invalid_client} with a correct secret. Secrets are
     * now stored as {@code {bcrypt}<hash>} and the encoder is delegating, so the prefix selects the
     * right algorithm.
     *
     * <p>The overload exists so seeding and tests can share the exact same code path.
     */
    public static RegisteredClient buildClient(SsoProperties.Bootstrap.SeedClient seed,
                                               org.springframework.security.crypto.password.PasswordEncoder encoder) {
        return buildClient(seed, encoder, false);
    }

    /**
     * Full form: {@code clientSecretPostEnabled} decides whether {@code client_secret_post} is
     * registered alongside {@code client_secret_basic} (P2-2, deploy gate 4).
     *
     * <p>The javadoc this replaces claimed {@code client_secret_post} was kept "because the legacy
     * ecosystem posts form-encoded credentials". That claim had no source: the legacy JSP never
     * called this token endpoint, no config or test exercised the method, and the review found no
     * client inventory. It is now a switch - default off - and {@code SecurityConfig} additionally
     * strips the POST-body converter at the endpoint, so an already-registered row cannot keep a
     * method that the deployment has decided against.
     */
    public static RegisteredClient buildClient(SsoProperties.Bootstrap.SeedClient seed,
                                               org.springframework.security.crypto.password.PasswordEncoder encoder,
                                               boolean clientSecretPostEnabled) {
        // Grant selection is driven by what the client actually is, not by "confidential vs public":
        // a service identity (no redirect URI, no interactive user) is client_credentials only.
        // Registering authorization_code for it trips RegisteredClient.Builder's invariant
        // ("redirectUris cannot be empty"), which is the correct framework behaviour, not a bug.
        boolean serviceIdentity = !seed.isPublicClient()
                && (seed.getRedirectUris() == null || seed.getRedirectUris().isEmpty());

        RegisteredClient.Builder b = RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId(seed.getClientId())
                .clientName(seed.getClientName() == null ? seed.getClientId() : seed.getClientName());

        if (seed.isPublicClient()) {
            b.clientAuthenticationMethod(ClientAuthenticationMethod.NONE);
        } else {
            String secret = seed.getClientSecret() == null ? "" : seed.getClientSecret();
            // Delegating encoder writes "{bcrypt}" itself; a null encoder (unit tests that only
            // build the object graph) still produces a valid prefixed value.
            String encoded = encoder != null
                    ? encoder.encode(secret)
                    : org.springframework.security.crypto.factory.PasswordEncoderFactories
                            .createDelegatingPasswordEncoder().encode(secret);
            b.clientSecret(encoded)
                    .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC);
            if (clientSecretPostEnabled) {
                b.clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST);
            }
        }

        if (seed.getRedirectUris() != null && !seed.getRedirectUris().isEmpty()) {
            seed.getRedirectUris().forEach(b::redirectUri);
        }
        if (seed.getScopes() != null) {
            seed.getScopes().forEach(b::scope);
        }

        if (serviceIdentity) {
            // 场景二 (architecture 3.2): server-to-server calls carry no user and no redirect.
            b.authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS);
        } else if (seed.isPublicClient()) {
            // PKCE-only interactive client: no client_credentials (it has no secret at all).
            b.authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                    .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN);
        } else {
            // interactive confidential client: full phase-1 grant set
            b.authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                    .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                    .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS);
        }

        b.clientSettings(ClientSettings.builder()
                .requireProofKey(seed.isPublicClient())
                .requireAuthorizationConsent(false) // first-party apps in phase 1
                .build());

        b.tokenSettings(TokenSettings.builder()
                .accessTokenTimeToLive(seed.isPublicClient()
                        ? java.time.Duration.ofMinutes(15) : java.time.Duration.ofMinutes(10))
                .refreshTokenTimeToLive(java.time.Duration.ofDays(30))
                .reuseRefreshTokens(false) // rotation, architecture 4.3
                .build());

        return b.build();
    }
}
