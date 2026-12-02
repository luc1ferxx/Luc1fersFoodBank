package io.github.luc1ferxx.foodbank;


import org.apache.tomcat.util.threads.VirtualThreadExecutor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.tomcat.TomcatProtocolHandlerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;


/**
 * Tomcat handles the application port's requests on virtual threads, as Spring Boot's own customizer for
 * spring.threads.virtual.enabled would; app.web.virtual-threads.enabled=false puts them back on the
 * server.tomcat.threads pool. spring.threads.virtual.enabled stays unset: it would also swap the 4-thread scheduler
 * (spring.task.scheduling.pool.size) for a SimpleAsyncTaskScheduler, which runs every fixed-delay {@code @Scheduled}
 * job on its one scheduler thread, so the hourly cleanup would hold up the outbox publisher again. The scheduled jobs,
 * the Kafka listener containers, the application's own executors and the management port (MANAGEMENT_SERVER_PORT,
 * whose child context does not apply this bean) stay on platform threads.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.web.virtual-threads.enabled", havingValue = "true", matchIfMissing = true)
public class VirtualThreadsConfig {

    @Bean
    TomcatProtocolHandlerCustomizer<?> virtualThreadsProtocolHandlerCustomizer() {
        return protocolHandler -> protocolHandler.setExecutor(new VirtualThreadExecutor("tomcat-handler-"));
    }
}
