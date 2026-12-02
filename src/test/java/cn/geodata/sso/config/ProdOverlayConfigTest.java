package cn.geodata.sso.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.PathResource;


/**
 * P2-2 / P2-3 (deploy gate 4): the production overlay must state the two new switches in the safe
 * direction, explicitly.
 *
 * <p>Both knobs have code-level defaults, but an overlay that predates them would silently fall
 * back to those defaults; a reviewer asked to sign off a deployment should be able to see the
 * decision in {@code deploy/application-prod.yml} rather than trust the default. The main
 * {@code application.yml} must state them too, so the default is documented where everyone reads
 * it.
 *
 * <p>Parsed with Spring's own {@link YamlPropertiesFactoryBean} (snakeyaml underneath) rather than a
 * grep, so the assertion works on the parsed structure, not on comment text.
 */
class ProdOverlayConfigTest {

    private static Properties load(Path path) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new PathResource(path));
        return yaml.getObject();
    }

    private static final Path REPO = Path.of("").toAbsolutePath();

    @Test
    @DisplayName("application-prod.yml: client_secret_post off, ledger policy FAIL_CLOSED")
    void prodOverlayStatesBothSwitches() {
        Properties prod = load(REPO.resolve("deploy/application-prod.yml"));
        assertEquals("false", String.valueOf(prod.get("sso.security.client-secret-post-enabled")),
                "the production overlay must explicitly disable client_secret_post");
        assertEquals("FAIL_CLOSED",
                String.valueOf(prod.get("sso.legacy.ledger-failure-policy")),
                "the production overlay must explicitly choose FAIL_CLOSED for the ledger");
    }

    @Test
    @DisplayName("application.yml defaults: both knobs documented in the safe direction")
    void mainConfigDocumentsDefaults() {
        Properties main = load(REPO.resolve("src/main/resources/application.yml"));
        assertEquals("false", String.valueOf(main.get("sso.security.client-secret-post-enabled")));
        assertEquals("FAIL_CLOSED", String.valueOf(main.get("sso.legacy.ledger-failure-policy")));
        assertFalse(String.valueOf(main.get("sso.legacy.ledger-failure-policy")).isEmpty());
    }
}
