package io.github.luc1ferxx.foodbank;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "spring.cache.type=redis")
@ActiveProfiles("h2")
class OnlineOrderApplicationTests {

    @Test
    void contextLoads() {
    }

}
