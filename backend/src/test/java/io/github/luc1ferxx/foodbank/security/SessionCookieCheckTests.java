package io.github.luc1ferxx.foodbank.security;


import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.server.Cookie;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;


import java.util.List;


class SessionCookieCheckTests {

    @Test
    void cookiesBrowsersKeep_shouldPass() {
        // Plain HTTP (local runs, the benches) and Kubernetes.
        SessionCookieCheck.check(cookie("SESSION", false, null, null), null);
        SessionCookieCheck.check(cookie("__Host-SESSION", true, null, null), null);
        SessionCookieCheck.check(cookie("__Host-SESSION", true, null, "/"), "/app");
        SessionCookieCheck.check(cookie("__Secure-SESSION", true, "example.com", "/cart"), null);
    }


    @Test
    void aPrefixTheOtherSettingsBreak_shouldFailTheStart() {
        for (Cookie cookie : List.of(
                cookie("__Host-SESSION", false, null, null),
                // Unset, Spring Session marks it Secure only on a request it sees as HTTPS.
                cookie("__Host-SESSION", null, null, null),
                // Browsers match the prefix in any case.
                cookie("__host-session", false, null, null),
                cookie("__Host-SESSION", true, "example.com", null),
                cookie("__Host-SESSION", true, null, "/cart"),
                cookie("__Secure-SESSION", false, null, null)
        )) {
            Assertions.assertThrows(IllegalArgumentException.class, () -> SessionCookieCheck.check(cookie, null),
                    cookie.getName() + " secure=" + cookie.getSecure());
        }
        // Without a path of its own the cookie gets the context path.
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> SessionCookieCheck.check(cookie("__Host-SESSION", true, null, null), "/app"));
    }


    /**
     * SESSION_COOKIE_NAME and SESSION_COOKIE_SECURE through application.yml, as the Kubernetes ConfigMap sets them.
     */
    @Test
    void theEnvironmentsCookieSettings_shouldReachTheCheck() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(ServerSettings.class);

        runner.run(context -> Assertions.assertNull(context.getStartupFailure()));
        runner.withPropertyValues("SESSION_COOKIE_NAME=__Host-SESSION", "SESSION_COOKIE_SECURE=true")
                .run(context -> Assertions.assertNull(context.getStartupFailure()));
        runner.withPropertyValues("SESSION_COOKIE_NAME=__Host-SESSION")
                .run(context -> {
                    Throwable cause = NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    Assertions.assertInstanceOf(IllegalArgumentException.class, cause);
                    Assertions.assertTrue(cause.getMessage().contains("__Host-SESSION"), cause.getMessage());
                });
    }


    private static Cookie cookie(String name, Boolean secure, String domain, String path) {
        Cookie cookie = new Cookie();
        cookie.setName(name);
        cookie.setSecure(secure);
        cookie.setDomain(domain);
        cookie.setPath(path);
        return cookie;
    }


    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ServerProperties.class)
    @Import(SessionCookieCheck.class)
    static class ServerSettings {
    }
}
