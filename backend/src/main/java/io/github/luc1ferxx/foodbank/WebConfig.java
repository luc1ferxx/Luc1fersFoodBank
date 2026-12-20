package io.github.luc1ferxx.foodbank;


import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.http.converter.yaml.JacksonYamlHttpMessageConverter;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.FlashMap;
import org.springframework.web.servlet.FlashMapManager;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;


import java.time.Duration;


/**
 * What a public request costs: the frontend's files are cached by the browser, and Spring MVC reads no session for a
 * public request.
 *
 * <p>Every file under /static/ outside demo/ has a content hash in its name (the frontend's postbuild check fails a
 * build with one that has not), so browsers and proxies keep it for a year without asking again. The demo pictures
 * under /static/demo/ keep their names and get a day, after which a browser loads them again. They carry no
 * Last-Modified: Spring dates every file in a jar with the jar's own time, so after a rollback, or from an old pod
 * during a rollout, a check would answer 304 for a newer picture the running jar does not have. server.compression
 * gzips the JS, CSS and SVG files from 2 KB up. Every other frontend file keeps Spring Security's no-store, index.html
 * above all, since it names the hashed files of its release.
 *
 * <p>The API answers JSON and never redirects with flash attributes, so the DispatcherServlet gets a FlashMapManager
 * that keeps none. Spring's default one looks the session up on every request, which made each public read of a
 * signed-in browser (the page, its files, the catalog) read and save its session in Redis, and fail while Redis hung.
 * spring.mvc.publish-request-handled-events: false removes the other lookup, the request event naming the session
 * and the user. With read replicas, routing still looks it up once, on a catalog cache miss (ReadYourWritesTracker).
 * Public reads therefore no longer renew the session, but for that lookup: SESSION_TIMEOUT counts from the last
 * signed-in request.
 */
@Configuration(proxyBeanMethods = false)
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // shortcut: the handler sets Cache-Control before its Range and precondition checks, so a 416 (or a 412, where
        // there is a Last-Modified) keeps it, and Tomcat gzips a 206 whose Content-Range counts the plain bytes.
        // Browsers send neither for these files; hide Range, If-Range and If-Unmodified-Since from these handlers
        // before a shared cache (a CDN) goes in front.
        registry.addResourceHandler("/static/demo/**")
                .addResourceLocations("classpath:/public/static/demo/")
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePublic())
                .setUseLastModified(false);
        registry.addResourceHandler("/static/**")
                .addResourceLocations("classpath:/public/static/")
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
    }


    @Override
    public void configureMessageConverters(HttpMessageConverters.ServerBuilder builder) {
        // The YAML converter Spring adds for springdoc's jackson-dataformat-yaml ignores the app's Jackson settings.
        builder.configureMessageConvertersList(converters ->
                converters.removeIf(JacksonYamlHttpMessageConverter.class::isInstance));
    }


    @Bean(DispatcherServlet.FLASH_MAP_MANAGER_BEAN_NAME)
    FlashMapManager noFlashMapManager() {
        return new NoFlashMaps();
    }


    private static final class NoFlashMaps implements FlashMapManager {

        @Override
        public FlashMap retrieveAndUpdate(HttpServletRequest request, HttpServletResponse response) {
            return null;
        }


        @Override
        public void saveOutputFlashMap(FlashMap flashMap, HttpServletRequest request, HttpServletResponse response) {
            // Nothing is kept: no handler here adds flash attributes.
        }
    }
}
