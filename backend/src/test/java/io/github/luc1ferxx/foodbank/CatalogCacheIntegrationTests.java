package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.cache.CatalogCaches;
import io.github.luc1ferxx.foodbank.cache.TwoLevelCache;
import io.github.luc1ferxx.foodbank.cache.TwoLevelCacheManager;
import io.github.luc1ferxx.foodbank.model.CatalogMenuItemDto;
import io.github.luc1ferxx.foodbank.model.UpdateMenuItemBody;
import io.github.luc1ferxx.foodbank.service.MenuItemService;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.ExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;


import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;


/**
 * End-to-end catalog caching on PostgreSQL and Redis: cached reads keep their JSON shape, admin writes evict
 * after commit (and not on rollback), HTTP caching headers, admin authorization and cache metrics.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                        "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration",
                "app.cache.delayed-double-delete=300ms",
                "app.catalog.http-max-age=30s",
                // Every unknown id is rechecked, so the 404 test cannot use up the interval of the next test.
                "app.catalog.unknown-restaurant-recheck-interval=0s"
        }
)
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureRestTestClient
class CatalogCacheIntegrationTests {

    @Container
    static PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("onlineorder")
            .withUsername("postgres")
            .withPassword("secret");

    @Container
    static GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private static final ParameterizedTypeReference<List<Map<String, Object>>> JSON_LIST = new ParameterizedTypeReference<>() {
    };


    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/demo");
        registry.add("app.kafka.enabled", () -> "false");
        registry.add("app.outbox.publisher-enabled", () -> "false");
        registry.add("app.cleanup.enabled", () -> "false");
        registry.add("app.security.rate-limit.enabled", () -> "false");
    }


    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TwoLevelCacheManager cacheManager;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private MenuItemService menuItemService;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    private long restaurantId;
    private long whopperId;


    @BeforeEach
    void createRestaurantAndResetCaches(TestInfo test) {
        if (test.getTags().contains("demo-catalog")) {
            // The standalone measurement starts from the three demo restaurants without a test kitchen.
            return;
        }
        String name = "Cache Test Kitchen " + System.nanoTime();
        jdbcTemplate.update(
                "INSERT INTO restaurants (name, address, image_url, phone) VALUES (?, ?, ?, ?)",
                name, "1 Cache Way", "https://example.com/kitchen.png", "(408) 555-0100"
        );
        restaurantId = jdbcTemplate.queryForObject("SELECT id FROM restaurants WHERE name = ?", Long.class, name);
        jdbcTemplate.update(
                "INSERT INTO menu_items (restaurant_id, name, description, price, image_url) VALUES (?, ?, ?, ?, ?)",
                restaurantId, "Whopper", "Flame grilled", new BigDecimal("5.00"), "https://example.com/whopper.png"
        );
        jdbcTemplate.update(
                "INSERT INTO menu_items (restaurant_id, name, description, price, image_url) VALUES (?, ?, ?, ?, ?)",
                restaurantId, "Fries", "Salted", new BigDecimal("2.50"), "https://example.com/fries.png"
        );
        whopperId = jdbcTemplate.queryForObject(
                "SELECT id FROM menu_items WHERE restaurant_id = ? AND name = 'Whopper'", Long.class, restaurantId
        );
        // The restaurant was inserted behind the cache's back; start every test from empty caches.
        cacheManager.getCaches().forEach(TwoLevelCache::clear);
    }


    /**
     * Compare the two responses the page loads, without compression or HTTP headers. By default the test uses
     * the small catalog already in the container. To measure 3, 100 and 1,000 restaurants in a fresh stack:
     * <pre>
     * CATALOG_PROBE=true ./gradlew test --rerun --tests '*CatalogCacheIntegrationTests.catalogPayloadProbe' \
     *     -x buildFrontend -x syncFrontendBuild --no-daemon
     * grep '^PROBE ' build/test-results/test/*CatalogCacheIntegrationTests.xml
     * </pre>
     */
    @Test
    @Tag("demo-catalog")
    void catalogPayloadProbe() {
        long firstId = jdbcTemplate.queryForObject("SELECT MIN(id) FROM restaurants", Long.class);
        int count = jdbcTemplate.queryForObject("SELECT count(*) FROM restaurants", Integer.class);
        compareCatalogReads(firstId, count);
        if (Boolean.parseBoolean(System.getenv("CATALOG_PROBE"))) {
            for (int size : List.of(100, 1000)) {
                // Copy the first restaurant and its menu, keeping the original demo entries.
                jdbcTemplate.update("""
                        WITH created AS (
                            INSERT INTO restaurants (name, address, image_url, phone, currency)
                            SELECT r.name || ' ' || g.id, r.address, r.image_url, r.phone, r.currency
                            FROM restaurants r CROSS JOIN generate_series(?, ?) g(id)
                            WHERE r.id = ? RETURNING id
                        )
                        INSERT INTO menu_items (restaurant_id, name, description, image_url, price, currency)
                        SELECT c.id, m.name, m.description, m.image_url, m.price, m.currency
                        FROM created c CROSS JOIN menu_items m WHERE m.restaurant_id = ?
                        """, count + 1, size, firstId, firstId);
                count = jdbcTemplate.queryForObject("SELECT count(*) FROM restaurants", Integer.class);
                Assertions.assertEquals(size, count);
                compareCatalogReads(firstId, count);
            }
        }
    }


    private void compareCatalogReads(long firstId, int restaurants) {
        int items = jdbcTemplate.queryForObject("SELECT count(*) FROM menu_items", Integer.class);
        String menuPath = "/restaurant/" + firstId + "/menu";
        int full = measureCatalogReads("/restaurants/menu", menuPath, restaurants, items);
        int summary = measureCatalogReads("/restaurants", menuPath, restaurants, items);
        Assertions.assertTrue(summary < full, "the page omits the unselected menus");
    }


    private int measureCatalogReads(String listPath, String menuPath, int restaurants, int items) {
        cacheManager.getCaches().forEach(TwoLevelCache::clear);
        int total = 0;
        for (String state : List.of("cold", "warm")) {
            double before = catalogDatabaseLoads();
            int listBytes = bodyBytes(listPath);
            int menuBytes = bodyBytes(menuPath);
            double loads = catalogDatabaseLoads() - before;
            total = listBytes + menuBytes;
            System.out.printf("PROBE n=%d items=%d list=%s state=%s body=%d menu=%d total=%d loads=%.0f%n",
                    restaurants, items, listPath, state, listBytes, menuBytes, total, loads);
            if (listPath.equals("/restaurants")) {
                Assertions.assertEquals(state.equals("cold") ? 2 : 0, loads, "list and selected menu only");
            }
        }
        return total;
    }


    private int bodyBytes(String path) {
        EntityExchangeResult<byte[]> response = restTestClient.get().uri(url(path))
                .headers(headers -> headers.set(HttpHeaders.ACCEPT_ENCODING, "identity"))
                .exchange().returnResult(byte[].class);
        Assertions.assertEquals(HttpStatus.OK, response.getStatus());
        Assertions.assertNull(response.getResponseHeaders().getFirst(HttpHeaders.CONTENT_ENCODING));
        return response.getResponseBody().length;
    }


    private double catalogDatabaseLoads() {
        return meterRegistry.find("cache.load").tags("level", "l2", "result", "success")
                .functionCounters().stream().mapToDouble(FunctionCounter::count).sum();
    }


    @Test
    void restaurantSummaries_shouldPopulateOnlyTheRestaurantCache() {
        double menuMisses = gets(CatalogCaches.MENU, "l1", "miss");
        EntityExchangeResult<List<Map<String, Object>>> summaries = getJsonList("/restaurants");

        Assertions.assertEquals(HttpStatus.OK, summaries.getStatus());
        Map<String, Object> restaurant = summaries.getResponseBody().stream()
                .filter(entry -> ((Number) entry.get("id")).longValue() == restaurantId)
                .findFirst()
                .orElseThrow();
        Assertions.assertEquals(List.of("id", "name", "address", "phone", "image_url", "currency"),
                new ArrayList<>(restaurant.keySet()));
        Assertions.assertEquals("USD", restaurant.get("currency"));
        Assertions.assertTrue(summaries.getResponseBody().stream().noneMatch(row -> row.containsKey("menu_items")));
        Assertions.assertTrue(redis.hasKey("onlineorder:cache:v2:restaurants::all"));
        Assertions.assertEquals(menuMisses, gets(CatalogCaches.MENU, "l1", "miss"));
        Assertions.assertFalse(menuCache().isCachedLocally(restaurantId));
        Assertions.assertFalse(redis.hasKey(menuKey()));
    }


    @Test
    void menuEndpoints_shouldKeepTheirJsonShapeAndFillTheGranularCaches() {
        EntityExchangeResult<List<Map<String, Object>>> menu = getJsonList("/restaurant/" + restaurantId + "/menu");

        Assertions.assertEquals(HttpStatus.OK, menu.getStatus());
        Assertions.assertEquals(2, menu.getResponseBody().size());
        Map<String, Object> whopper = menu.getResponseBody().get(0);
        Assertions.assertEquals(List.of("id", "restaurant_id", "name", "description", "price", "currency", "image_url"), new ArrayList<>(whopper.keySet()));
        Assertions.assertEquals("USD", whopper.get("currency"));
        Assertions.assertEquals(whopperId, ((Number) whopper.get("id")).longValue());
        Assertions.assertEquals(restaurantId, ((Number) whopper.get("restaurant_id")).longValue());
        Assertions.assertEquals(0, new BigDecimal("5.00").compareTo(new BigDecimal(whopper.get("price").toString())));
        Assertions.assertTrue(redis.hasKey(menuKey()), "menu::<restaurantId> is written to Redis");
        Assertions.assertTrue(menuCache().isCachedLocally(restaurantId), "and kept in L1");

        EntityExchangeResult<List<Map<String, Object>>> restaurants = getJsonList("/restaurants/menu");

        Assertions.assertEquals(HttpStatus.OK, restaurants.getStatus());
        Map<String, Object> restaurant = restaurants.getResponseBody().stream()
                .filter(entry -> ((Number) entry.get("id")).longValue() == restaurantId)
                .findFirst()
                .orElseThrow();
        Assertions.assertEquals(List.of("id", "name", "address", "phone", "image_url", "currency", "menu_items"), new ArrayList<>(restaurant.keySet()));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> menuItems = (List<Map<String, Object>>) restaurant.get("menu_items");
        Assertions.assertEquals(List.of("id", "name", "description", "price", "currency", "image_url"), new ArrayList<>(menuItems.get(0).keySet()));
        Assertions.assertTrue(redis.hasKey("onlineorder:cache:v2:restaurants::all"));
        Assertions.assertFalse(redis.hasKey("restaurants::SimpleKey []"), "the old single all-in-one key is gone");
    }


    @Test
    void unknownRestaurantMenu_shouldBeA404AnsweredWithoutCachingAnEmptyMenu() {
        EntityExchangeResult<Map> response = restTestClient.get()
                .uri(url("/restaurant/987654321/menu"))
                .exchange()
                .returnResult(Map.class);

        Assertions.assertEquals(HttpStatus.NOT_FOUND, response.getStatus());
        Assertions.assertEquals("NOT_FOUND", response.getResponseBody().get("code"));
        Assertions.assertEquals("Restaurant not found", response.getResponseBody().get("message"));
        Assertions.assertFalse(menuCache().isCachedLocally(987654321L));
        Assertions.assertFalse(redis.hasKey("onlineorder:cache:v2:menu::987654321"));
    }


    @Test
    void restaurantInsertedBehindTheCache_shouldBeServedRightAwayAndRefreshTheCachedList() {
        getJsonList("/restaurants/menu");
        Assertions.assertTrue(redis.hasKey("onlineorder:cache:v2:restaurants::all"));
        String name = "Seeded Later " + System.nanoTime();
        jdbcTemplate.update("INSERT INTO restaurants (name, address, image_url, phone) VALUES (?, ?, ?, ?)", name, "2 Seed St", "", "");
        long newRestaurantId = jdbcTemplate.queryForObject("SELECT id FROM restaurants WHERE name = ?", Long.class, name);
        jdbcTemplate.update(
                "INSERT INTO menu_items (restaurant_id, name, description, price, image_url) VALUES (?, ?, ?, ?, ?)",
                newRestaurantId, "Soup", "Hot", new BigDecimal("4.00"), ""
        );

        EntityExchangeResult<List<Map<String, Object>>> menu = getJsonList("/restaurant/" + newRestaurantId + "/menu");

        Assertions.assertEquals(HttpStatus.OK, menu.getStatus(), "not a 404 until the cached list expires");
        Assertions.assertEquals("Soup", menu.getResponseBody().get(0).get("name"));
        Assertions.assertTrue(getJsonList("/restaurants/menu").getResponseBody().stream()
                .anyMatch(entry -> ((Number) entry.get("id")).longValue() == newRestaurantId), "the stale list was evicted");
        // Let the delayed second delete of restaurants::all run now rather than during another test.
        await(() -> !redis.hasKey("onlineorder:cache:v2:restaurants::all"), "the delayed second delete ran");
    }


    @Test
    void adminMenuItemUpdate_shouldEvictTheMenuAfterCommitAndServeTheNewValues() {
        getJsonList("/restaurant/" + restaurantId + "/menu");
        Assertions.assertTrue(redis.hasKey(menuKey()));
        String adminCookie = login("demo@example.com", "demo123");

        EntityExchangeResult<Map> update = patch(
                "/admin/menu-items/" + whopperId,
                Map.of("name", "Double Whopper", "price", new BigDecimal("7.25")),
                adminCookie
        );

        Assertions.assertEquals(HttpStatus.OK, update.getStatus());
        Assertions.assertEquals("Double Whopper", update.getResponseBody().get("name"));
        Assertions.assertEquals("Flame grilled", update.getResponseBody().get("description"), "omitted fields are unchanged");
        Assertions.assertEquals(restaurantId, ((Number) update.getResponseBody().get("restaurant_id")).longValue());
        Assertions.assertFalse(redis.hasKey(menuKey()), "evicted from Redis by the time the response is sent");
        Assertions.assertFalse(menuCache().isCachedLocally(restaurantId), "and from L1");

        Map<String, Object> whopper = getJsonList("/restaurant/" + restaurantId + "/menu").getResponseBody().get(0);
        Assertions.assertEquals("Double Whopper", whopper.get("name"));
        Assertions.assertEquals(0, new BigDecimal("7.25").compareTo(new BigDecimal(whopper.get("price").toString())));
    }


    @Test
    void menuItemUpdate_shouldEvictOnlyAfterCommitAndNothingOnRollback() {
        getJsonList("/restaurant/" + restaurantId + "/menu");
        UpdateMenuItemBody newPrice = new UpdateMenuItemBody(null, null, new BigDecimal("9.99"));

        transactionTemplate.executeWithoutResult(status -> {
            menuItemService.updateMenuItem(whopperId, newPrice);
            Assertions.assertTrue(redis.hasKey(menuKey()), "nothing is evicted before the commit");
            status.setRollbackOnly();
        });

        Assertions.assertTrue(redis.hasKey(menuKey()), "rollback: Redis entry kept");
        Assertions.assertTrue(menuCache().isCachedLocally(restaurantId), "rollback: L1 entry kept");
        Assertions.assertEquals(0, new BigDecimal("5.00").compareTo(priceInDatabase(whopperId)));
        Assertions.assertEquals(0, new BigDecimal("5.00").compareTo(cachedWhopperPrice()));

        transactionTemplate.executeWithoutResult(status -> {
            menuItemService.updateMenuItem(whopperId, newPrice);
            Assertions.assertTrue(redis.hasKey(menuKey()), "still cached inside the transaction");
        });

        Assertions.assertFalse(redis.hasKey(menuKey()), "commit: evicted");
        Assertions.assertFalse(menuCache().isCachedLocally(restaurantId));
        Assertions.assertEquals(0, new BigDecimal("9.99").compareTo(cachedWhopperPrice()));
    }


    @Test
    void delayedSecondDelete_shouldRemoveAStaleMenuCachedRightAfterTheCommit() {
        List<CatalogMenuItemDto> staleMenu = menuItemService.getMenu(restaurantId);
        menuItemService.updateMenuItem(whopperId, new UpdateMenuItemBody(null, null, new BigDecimal("8.50")));

        // A reader that loaded the old rows before the commit writes them back after the first delete.
        menuCache().put(restaurantId, staleMenu);
        Assertions.assertTrue(redis.hasKey(menuKey()));

        await(() -> !redis.hasKey(menuKey()) && !menuCache().isCachedLocally(restaurantId), "the delayed delete removes the stale entry");
        Assertions.assertEquals(0, new BigDecimal("8.50").compareTo(cachedWhopperPrice()));
    }


    @Test
    void adminRestaurantUpdate_shouldEvictTheRestaurantList() {
        String summaryEtag = getJsonList("/restaurants").getResponseHeaders().getETag();
        Assertions.assertTrue(redis.hasKey("onlineorder:cache:v2:restaurants::all"));
        String adminCookie = login("demo@example.com", "demo123");

        EntityExchangeResult<Map> update = patch(
                "/admin/restaurants/" + restaurantId,
                Map.of("name", "Renamed Kitchen " + restaurantId, "phone", "(408) 555-0199"),
                adminCookie
        );

        Assertions.assertEquals(HttpStatus.OK, update.getStatus());
        Assertions.assertEquals("1 Cache Way", update.getResponseBody().get("address"));
        Assertions.assertFalse(redis.hasKey("onlineorder:cache:v2:restaurants::all"));
        Assertions.assertNotEquals(summaryEtag, getJsonList("/restaurants").getResponseHeaders().getETag());
        Map<String, Object> restaurant = getJsonList("/restaurants/menu").getResponseBody().stream()
                .filter(entry -> ((Number) entry.get("id")).longValue() == restaurantId)
                .findFirst()
                .orElseThrow();
        Assertions.assertEquals("Renamed Kitchen " + restaurantId, restaurant.get("name"));
        Assertions.assertEquals("(408) 555-0199", restaurant.get("phone"));
        // Let the delayed second delete of restaurants::all run now rather than during another test.
        await(() -> !redis.hasKey("onlineorder:cache:v2:restaurants::all"), "the delayed second delete ran");
    }


    @Test
    void adminCatalogEndpoints_shouldRequireTheAdminRoleAndValidateInput() {
        Map<String, Object> body = Map.of("price", new BigDecimal("1.00"));
        Assertions.assertEquals(HttpStatus.UNAUTHORIZED, patch("/admin/menu-items/" + whopperId, body, null).getStatus());
        Assertions.assertEquals(HttpStatus.UNAUTHORIZED, patch("/admin/restaurants/" + restaurantId, Map.of("name", "x"), null).getStatus());

        String userCookie = signupAndLoginUser();
        EntityExchangeResult<Map> userResponse = patch("/admin/menu-items/" + whopperId, body, userCookie);
        Assertions.assertEquals(HttpStatus.FORBIDDEN, userResponse.getStatus());
        Assertions.assertEquals("FORBIDDEN", userResponse.getResponseBody().get("code"));
        Assertions.assertEquals(HttpStatus.FORBIDDEN, patch("/admin/restaurants/" + restaurantId, Map.of("name", "x"), userCookie).getStatus());
        Assertions.assertEquals(0, new BigDecimal("5.00").compareTo(priceInDatabase(whopperId)), "rejected writes change nothing");

        String adminCookie = login("demo@example.com", "demo123");
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, patch("/admin/menu-items/" + whopperId, Map.of("price", -1), adminCookie).getStatus());
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, patch("/admin/menu-items/" + whopperId, Map.of("name", "   "), adminCookie).getStatus());
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, patch("/admin/menu-items/" + whopperId, Map.of(), adminCookie).getStatus());
        Assertions.assertEquals(HttpStatus.NOT_FOUND, patch("/admin/menu-items/987654321", body, adminCookie).getStatus());
        Assertions.assertEquals(HttpStatus.NOT_FOUND, patch("/admin/restaurants/987654321", Map.of("name", "x"), adminCookie).getStatus());
        Assertions.assertEquals(HttpStatus.OK, patch("/admin/menu-items/" + whopperId, body, adminCookie).getStatus());
        Assertions.assertEquals(0, new BigDecimal("1.00").compareTo(priceInDatabase(whopperId)));

        // Prices are set in the restaurant's currency only (the test restaurant prices in USD).
        EntityExchangeResult<Map> otherCurrency = patch(
                "/admin/menu-items/" + whopperId,
                Map.of("price", new BigDecimal("2.00"), "currency", "EUR"),
                adminCookie
        );
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, otherCurrency.getStatus());
        Assertions.assertEquals("CURRENCY_MISMATCH", otherCurrency.getResponseBody().get("code"));
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, patch("/admin/menu-items/" + whopperId,
                Map.of("price", new BigDecimal("2.00"), "currency", "usd"), adminCookie).getStatus());
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, patch("/admin/menu-items/" + whopperId,
                Map.of("currency", "USD"), adminCookie).getStatus(), "a currency without a price");
        Assertions.assertEquals(0, new BigDecimal("1.00").compareTo(priceInDatabase(whopperId)), "rejected writes change nothing");
        EntityExchangeResult<Map> sameCurrency = patch(
                "/admin/menu-items/" + whopperId,
                Map.of("price", new BigDecimal("2.00"), "currency", "USD"),
                adminCookie
        );
        Assertions.assertEquals(HttpStatus.OK, sameCurrency.getStatus());
        Assertions.assertEquals("USD", sameCurrency.getResponseBody().get("currency"));
        Assertions.assertEquals(0, new BigDecimal("2.00").compareTo(priceInDatabase(whopperId)));

        // A restaurant priced in yen takes whole yen only.
        jdbcTemplate.update("INSERT INTO restaurants (name, currency) VALUES ('Yen Ramen', 'JPY')");
        Long yenRestaurant = jdbcTemplate.queryForObject("SELECT id FROM restaurants WHERE name = 'Yen Ramen'", Long.class);
        jdbcTemplate.update("INSERT INTO menu_items (restaurant_id, name, price, currency) VALUES (?, 'Ramen', 900, 'JPY')",
                yenRestaurant);
        Long ramen = jdbcTemplate.queryForObject("SELECT id FROM menu_items WHERE restaurant_id = ?", Long.class, yenRestaurant);
        EntityExchangeResult<Map> fractionalYen = patch("/admin/menu-items/" + ramen, Map.of("price", new BigDecimal("950.50")), adminCookie);
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, fractionalYen.getStatus());
        Assertions.assertEquals("INVALID_AMOUNT", fractionalYen.getResponseBody().get("code"));
        EntityExchangeResult<Map> wholeYen = patch("/admin/menu-items/" + ramen, Map.of("price", 950), adminCookie);
        Assertions.assertEquals(HttpStatus.OK, wholeYen.getStatus());
        Assertions.assertEquals("JPY", wholeYen.getResponseBody().get("currency"));
        jdbcTemplate.update("DELETE FROM restaurants WHERE id = ?", yenRestaurant);
    }


    @Test
    void catalogGets_shouldBePubliclyCacheableWithEtagsAndAnswer304() {
        for (String path : List.of("/restaurants", "/restaurants/menu", "/restaurant/" + restaurantId + "/menu")) {
            EntityExchangeResult<String> first = restTestClient.get().uri(url(path)).exchange().returnResult(String.class);
            Assertions.assertEquals(HttpStatus.OK, first.getStatus());
            String etag = first.getResponseHeaders().getETag();
            Assertions.assertNotNull(etag, path);
            Assertions.assertTrue(etag.matches("\"[0-9a-f]{32}\""), etag);
            Assertions.assertEquals("max-age=30, public", first.getResponseHeaders().getCacheControl(), path);
            Assertions.assertNull(first.getResponseHeaders().getFirst(HttpHeaders.PRAGMA), "Spring Security's no-cache headers are not added");
            Assertions.assertNull(first.getResponseHeaders().getFirst(HttpHeaders.EXPIRES));
            assertSecurityHeaders(first.getResponseHeaders());

            EntityExchangeResult<String> second = restTestClient.get().uri(url(path)).exchange().returnResult(String.class);
            Assertions.assertEquals(etag, second.getResponseHeaders().getETag(), "same catalog, same ETag");

            HttpHeaders conditional = new HttpHeaders();
            conditional.setIfNoneMatch(etag);
            EntityExchangeResult<String> notModified = restTestClient.get()
                    .uri(url(path))
                    .headers(requestHeaders -> requestHeaders.addAll(conditional))
                    .exchange()
                    .returnResult(String.class);
            Assertions.assertEquals(HttpStatus.NOT_MODIFIED, notModified.getStatus(), path);
            Assertions.assertNull(notModified.getResponseBody());
            Assertions.assertEquals(etag, notModified.getResponseHeaders().getETag());
            Assertions.assertEquals("max-age=30, public", notModified.getResponseHeaders().getCacheControl());
            assertSecurityHeaders(notModified.getResponseHeaders());
        }

        String menuPath = "/restaurant/" + restaurantId + "/menu";
        String summaryEtag = getJsonList("/restaurants").getResponseHeaders().getETag();
        String menuEtag = restTestClient.get().uri(url(menuPath)).exchange().returnResult(String.class)
                .getResponseHeaders().getETag();
        String allEtag = restTestClient.get().uri(url("/restaurants/menu")).exchange().returnResult(String.class)
                .getResponseHeaders().getETag();
        EntityExchangeResult<Map> update = patch(
                "/admin/menu-items/" + whopperId,
                Map.of("price", new BigDecimal("6.75")),
                login("demo@example.com", "demo123")
        );
        Assertions.assertTrue(update.getResponseHeaders().getCacheControl().contains("no-store"), "other responses keep no-store");
        Assertions.assertEquals(summaryEtag, getJsonList("/restaurants").getResponseHeaders().getETag(),
                "a menu price change leaves the restaurant summaries unchanged");

        for (Map.Entry<String, String> previous : Map.of(menuPath, menuEtag, "/restaurants/menu", allEtag).entrySet()) {
            HttpHeaders conditional = new HttpHeaders();
            conditional.setIfNoneMatch(previous.getValue());
            EntityExchangeResult<String> changed = restTestClient.get()
                    .uri(url(previous.getKey()))
                    .headers(requestHeaders -> requestHeaders.addAll(conditional))
                    .exchange()
                    .returnResult(String.class);
            Assertions.assertEquals(HttpStatus.OK, changed.getStatus(), previous.getKey());
            Assertions.assertNotEquals(previous.getValue(), changed.getResponseHeaders().getETag());
            Assertions.assertTrue(changed.getResponseBody().contains("6.75"), changed.getResponseBody());
        }
    }


    @Test
    void cacheMetrics_shouldReportL1AndL2HitsAndMisses() {
        getJsonList("/restaurant/" + restaurantId + "/menu");
        getJsonList("/restaurant/" + restaurantId + "/menu");

        Assertions.assertTrue(gets("menu", "l1", "hit") >= 1);
        Assertions.assertTrue(gets("menu", "l1", "miss") >= 1);
        Assertions.assertTrue(gets("menu", "l2", "miss") >= 1);
        FunctionCounter databaseLoads = meterRegistry.find("cache.load")
                .tags("cache", "menu", "level", "l2", "result", "success")
                .functionCounter();
        Assertions.assertNotNull(databaseLoads);
        Assertions.assertTrue(databaseLoads.count() >= 1);
        Assertions.assertNotNull(meterRegistry.find("cache.gets").tags("cache", "menu", "level", "l2", "result", "error").functionCounter());
        Assertions.assertNotNull(meterRegistry.find("cache.gets").tags("cache", "menu", "level", "l2", "result", "skipped").functionCounter());
        Assertions.assertNotNull(meterRegistry.find("cache.gets").tags("cache", "menu", "level", "l2", "result", "hit").functionCounter());
        Assertions.assertNotNull(meterRegistry.find("cache.gets").tags("cache.manager", "cacheManager").functionCounter(),
                "bound by Spring Boot's cache metrics registrar");
    }


    private void assertSecurityHeaders(HttpHeaders headers) {
        Assertions.assertTrue(headers.getFirst("Content-Security-Policy").contains("default-src 'self'"));
        Assertions.assertEquals("nosniff", headers.getFirst("X-Content-Type-Options"));
        Assertions.assertEquals("SAMEORIGIN", headers.getFirst("X-Frame-Options"));
        Assertions.assertNotNull(headers.getFirst("Referrer-Policy"));
    }


    private double gets(String cache, String level, String result) {
        FunctionCounter counter = meterRegistry.find("cache.gets")
                .tags("cache", cache, "level", level, "result", result)
                .functionCounter();
        return counter == null ? 0 : counter.count();
    }


    private BigDecimal cachedWhopperPrice() {
        return menuItemService.getMenu(restaurantId).stream()
                .filter(item -> item.id() == whopperId)
                .findFirst()
                .orElseThrow()
                .price();
    }


    private BigDecimal priceInDatabase(long menuItemId) {
        return jdbcTemplate.queryForObject("SELECT price FROM menu_items WHERE id = ?", BigDecimal.class, menuItemId);
    }


    private TwoLevelCache menuCache() {
        return cacheManager.getTwoLevelCache(CatalogCaches.MENU);
    }


    private String menuKey() {
        return "onlineorder:cache:v2:menu::" + restaurantId;
    }


    private EntityExchangeResult<List<Map<String, Object>>> getJsonList(String path) {
        return restTestClient.get().uri(url(path)).exchange().returnResult(JSON_LIST);
    }


    private EntityExchangeResult<Map> patch(String path, Map<String, ?> body, String sessionCookie) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (sessionCookie != null) {
            headers.add(HttpHeaders.COOKIE, sessionCookie);
        }
        return restTestClient.patch()
                .uri(url(path))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body(body)
                .exchange()
                .returnResult(Map.class);
    }


    private String signupAndLoginUser() {
        String email = "catalog-user-" + System.nanoTime() + "@example.com";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ExchangeResult signupResponse = restTestClient.post()
                .uri(url("/signup"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body(Map.of(
                        "email", email,
                        "password", "demo123",
                        "first_name", "Catalog",
                        "last_name", "User"
                ))
                .exchange()
                .returnResult();
        Assertions.assertEquals(HttpStatus.CREATED, signupResponse.getStatus());
        return login(email, "demo123");
    }


    private String login(String email, String password) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", email);
        form.add("password", password);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        EntityExchangeResult<String> response = restTestClient.post()
                .uri(url("/login"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body(form)
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.OK, response.getStatus());
        String sessionCookie = response.getResponseHeaders().getFirst(HttpHeaders.SET_COOKIE);
        Assertions.assertNotNull(sessionCookie);
        return sessionCookie.split(";", 2)[0];
    }


    private static void await(BooleanSupplier condition, String description) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }
        Assertions.fail("Timed out waiting until " + description);
    }


    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
