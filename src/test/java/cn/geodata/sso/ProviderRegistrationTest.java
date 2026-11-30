package cn.geodata.sso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import cn.geodata.sso.user.LegacyDualPasswordAuthenticationProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.test.context.ActiveProfiles;

/**
 * Field guard for P0-新2: the authentication provider must be registered exactly ONCE.
 *
 * <p>How the defect worked: the class carried {@code @Component} (so it became a bean and, being an
 * {@link AuthenticationProvider}, was collected into the global {@code AuthenticationManager} that
 * Spring Security auto-configures from provider beans) <em>and</em> {@code SecurityConfig.casChain}
 * also called {@code .authenticationProvider(provider)} (so the same instance sat in the local
 * {@code ProviderManager} of the CAS chain). On a failed attempt the local manager ran it, got
 * {@code BadCredentialsException}, and delegated to the parent - which ran it again. Two audit rows
 * per attempt, and the configured threshold of 5 tripped on the third try.
 *
 * <p>The behavioural consequence is asserted in {@code BaselineReviewR2HttpTest}; this class asserts
 * the structural precondition, so a future {@code @Component} added back fails immediately and
 * loudly instead of only shifting the lock threshold.
 */
@SpringBootTest
@ActiveProfiles("test")
class ProviderRegistrationTest {

    @Autowired(required = false)
    private LegacyDualPasswordAuthenticationProvider injectedProvider;

    @Autowired
    private ObjectProvider<AuthenticationProvider> providerBeans;

    @Test
    @DisplayName("P0-新2: LegacyDualPasswordAuthenticationProvider is NOT a Spring bean")
    void providerIsNotABean() {
        assertNull(injectedProvider,
                "the provider must not be a bean: a bean lands in the global AuthenticationManager "
                        + "while SecurityConfig also registers it in the CAS chain, and every failed login "
                        + "then executes it twice (2 audit rows, lock at 3 of 5). Remove @Component.");
    }

    @Test
    @DisplayName("P0-新2: no AuthenticationProvider bean of that type exists at all")
    void noProviderBeanOfThatType() {
        List<String> offenders = new ArrayList<>();
        providerBeans.orderedStream()
                .filter(p -> p instanceof LegacyDualPasswordAuthenticationProvider)
                .forEach(p -> offenders.add(p.getClass().getName()));
        assertEquals(List.of(), offenders,
                "found provider bean(s) " + offenders + "; the single registration happens in "
                        + "SecurityConfig.casChain with a plain `new`, never as a bean");
    }

    @Test
    @DisplayName("P0-新2: @Component never comes back onto the provider class")
    void providerClassIsNotAnnotatedAsComponent() throws IOException {
        String source = Files.readString(
                Path.of("src/main/java/cn/geodata/sso/user/LegacyDualPasswordAuthenticationProvider.java"),
                StandardCharsets.UTF_8);
        // Strip both comment styles first: this class's own javadoc explains the defect and quotes
        // "@Component", so a raw substring search would match the explanation, not an annotation.
        String code = source.replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("(?m)//.*$", " ");
        assertFalse(code.contains("@Component"),
                "LegacyDualPasswordAuthenticationProvider must stay a plain class; registration happens "
                        + "once, in SecurityConfig.casChain");
        assertFalse(code.contains("org.springframework.stereotype.Component"),
                "the Component import was also removed on purpose");
    }
}
