package ae.vattool.platform.web;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class OutboundUrlGuardTest {

    private final OutboundUrlGuard demo = new OutboundUrlGuard(false, List.of("http://localhost:18097"));

    @Test
    void anAllowedOriginPassesThoughItIsInternal() {
        assertThatCode(() -> demo.check("http://localhost:18097/hooks/billing")).doesNotThrowAnyException();
        assertThatCode(() -> demo.check("HTTP://LOCALHOST:18097/erp/al-noor")).doesNotThrowAnyException();
    }

    @Test
    void everythingElseInternalIsStillRefused() {
        assertThatThrownBy(() -> demo.check("http://localhost:18091/actuator/prometheus")).hasMessageContaining("HTTPS");
        assertThatThrownBy(() -> demo.check("https://localhost:18097/hooks/billing")).hasMessageContaining("internal");
        assertThatThrownBy(() -> demo.check("https://169.254.169.254/opc/v2/instance/")).hasMessageContaining("internal");
        assertThatThrownBy(() -> demo.check("http://127.0.0.1:18097/hooks/billing")).hasMessageContaining("HTTPS");
    }

    @Test
    void userInfoCannotDisguiseAnotherHost() {
        assertThatThrownBy(() -> demo.check("http://localhost:18097@169.254.169.254/")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> demo.check("http://user@localhost:18097/hooks/billing")).isInstanceOf(DomainException.class);
    }

    @Test
    void withNoAllowedOriginsTheGuardIsUnchanged() {
        OutboundUrlGuard prod = new OutboundUrlGuard(false, List.of());
        assertThatThrownBy(() -> prod.check("http://localhost:18097/hooks/billing")).hasMessageContaining("HTTPS");
        assertThatCode(() -> new OutboundUrlGuard(true, List.of()).check("http://localhost:18097/x")).doesNotThrowAnyException();
    }
}
