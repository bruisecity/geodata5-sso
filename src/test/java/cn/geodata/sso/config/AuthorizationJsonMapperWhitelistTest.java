package cn.geodata.sso.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * P2-4 (deploy gate 4): the polymorphic allow-list must cover exactly what the authorization store
 * round-trips, and nothing more.
 *
 * <p>The inventory is not a guess: it was dumped from the {@code oauth2_authorization} table after
 * running the full authorization-code + client-credentials + refresh flows (see verification.md
 * P2 section). Observed type ids outside Spring's own allow-lists were exactly two:
 * {@code cn.geodata.sso.user.CasUserPrincipal} and {@code java.util.ImmutableCollections$*}. The
 * old whitelist used wide package prefixes ({@code allowIfSubType("java.util.")} is a
 * {@code startsWith} match), which is why the review called it "too broad".
 *
 * <p>These tests pin both directions:
 * <ul>
 *   <li><strong>Positive:</strong> every type the store actually persists still deserializes
 *       (the 49/49 regression suite covers the end-to-end path; here the risky JDK shapes are
 *       exercised directly).</li>
 *   <li><strong>Negative:</strong> a type id that is NOT on the list is refused - an attacker who
 *       can influence a serialized blob cannot pull an arbitrary gadget type into the mapper.</li>
 * </ul>
 */
class AuthorizationJsonMapperWhitelistTest {

    private final tools.jackson.databind.json.JsonMapper mapper =
            AuthorizationServerConfig.authorizationJsonMapper();

    @Test
    @DisplayName("positive: the JDK immutable-collection shapes the store really writes still round-trip")
    void jdkImmutableShapesRoundTrip() {
        // Same path as production: serialize the REAL value, then reload it. The exact wire format
        // ({"@class":"java.util.ImmutableCollections$Map1","k":"v"} as AsProperty, wrapped values
        // as ["class-id", [..]] arrays) was confirmed with a standalone probe against this mapper.
        Map<String, List<String>> holder = Map.of("v", List.of("openid", "profile"));
        String json = "{\"@class\":\"java.util.LinkedHashMap\","
                + mapper.writeValueAsString(holder).substring(1);
        Map<?, ?> back = (Map<?, ?>) mapper.readValue(json, Object.class);
        assertEquals(List.of("openid", "profile"), back.get("v"), "List12 round-trip broke");

        Map<String, Set<String>> setHolder = Map.of("v", Set.of("openid"));
        String setJson = "{\"@class\":\"java.util.LinkedHashMap\","
                + mapper.writeValueAsString(setHolder).substring(1);
        Map<?, ?> setBack = (Map<?, ?>) mapper.readValue(setJson, Object.class);
        assertEquals(1, ((java.util.Collection<?>) setBack.get("v")).size(), "Set12 round-trip broke");

        Map<String, Map<String, String>> mapHolder = Map.of("v", Map.of("k", "v"));
        String mapJson = "{\"@class\":\"java.util.LinkedHashMap\","
                + mapper.writeValueAsString(mapHolder).substring(1);
        Map<?, ?> mapBack = (Map<?, ?>) mapper.readValue(mapJson, Object.class);
        assertTrue(mapBack.get("v") instanceof Map && "v".equals(
                ((Map<?, ?>) mapBack.get("v")).get("k")), "Map1 round-trip broke");
    }

    @Test
    @DisplayName("negative: an application type id outside the whitelist is refused")
    void nonWhitelistedAppTypeRefused() {
        // A polymorphic payload whose @class names a type NOT on the allow-list. Before the
        // narrowing this class sat under a wide "cn.geodata.sso." prefix; it must now be refused.
        String malicious = "{\"@class\":\"cn.geodata.sso.config.WhitelistProbeGadget\",\"x\":1}";
        assertThrows(Exception.class, () -> mapper.readValue(malicious, Object.class),
                "a type id outside the allow-list must not deserialize");
    }

    @Test
    @DisplayName("negative: a JDK collection gadget shape outside the anchored pattern is refused")
    void nonWhitelistedJdkTypeRefused() {
        // java.util.PriorityQueue is a classic deserialization gadget and is NOT covered by the
        // anchored java.util.ImmutableCollections$.* pattern, nor by Spring's allow-lists.
        String gadget = "{\"@class\":\"java.util.PriorityQueue\",\"x\":1}";
        assertThrows(Exception.class, () -> mapper.readValue(gadget, Object.class),
                "java.util.PriorityQueue must not deserialize through the allow-list");
    }

    @Test
    @DisplayName("positive: the authenticated principal (CasUserPrincipal) still round-trips")
    void casUserPrincipalRoundTrip() {
        // Production path, end to end: serialize the real principal (attributes + authorities
        // exactly as the provider builds them), reload it inside a typed map, and get the same
        // object back. This is the path that 500'd in the e2e test before the Pattern-overload fix.
        cn.geodata.sso.user.CasUserPrincipal principal = new cn.geodata.sso.user.CasUserPrincipal(
                "zhangsan", "42", Map.of("username", "zhangsan"),
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER")));
        String inner = mapper.writeValueAsString(Map.of("principal", principal));
        String json = "{\"@class\":\"java.util.LinkedHashMap\"," + inner.substring(1);
        Map<?, ?> back = (Map<?, ?>) mapper.readValue(json, Object.class);
        Object principalBack = back.get("principal");
        assertTrue(principalBack instanceof cn.geodata.sso.user.CasUserPrincipal,
                "the principal must come back as CasUserPrincipal, got: " + principalBack);
        assertEquals("zhangsan",
                ((cn.geodata.sso.user.CasUserPrincipal) principalBack).getUsername());
        // Instant is on Spring's own allow-list (CoreJacksonModule). In the store it appears as a
        // typed value inside a map, which is the shape that actually exercises the allow-list.
        String instantJson = "{\"@class\":\"java.util.LinkedHashMap\","
                + mapper.writeValueAsString(Map.of("at", Instant.now())).substring(1);
        Map<?, ?> instantBack = (Map<?, ?>) mapper.readValue(instantJson, Object.class);
        assertTrue(instantBack.get("at") instanceof Instant,
                "Instant must round-trip through Spring's allow-list: " + instantBack.get("at"));
    }
}
