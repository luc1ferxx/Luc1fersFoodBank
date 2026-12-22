package io.github.luc1ferxx.foodbank;


import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;


import java.util.Map;
import java.util.stream.Collectors;


class ProductionDefaultsTests {

    /** Without the test defaults of config/application.yml: Kubernetes sets none of these. */
    @Test
    void whatTheTestsTurnOff_shouldBeOnInProduction() {
        Map<String, String> expected = Map.of(
                "spring.cache.type", "redis",
                "app.kafka.enabled", "true",
                "app.outbox.publisher-enabled", "true",
                "app.cleanup.enabled", "true",
                "app.partitions.maintenance-enabled", "true",
                "app.security.rate-limit.enabled", "true",
                "app.push.fanout", "redis"
        );
        new ApplicationContextRunner()
                .withPropertyValues("spring.config.location=classpath:/")
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .run(context -> Assertions.assertEquals(expected, expected.keySet().stream()
                        .collect(Collectors.toMap(key -> key, context.getEnvironment()::getRequiredProperty))));
    }
}
