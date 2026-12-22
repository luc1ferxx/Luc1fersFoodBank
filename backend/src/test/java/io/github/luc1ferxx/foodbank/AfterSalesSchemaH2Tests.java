package io.github.luc1ferxx.foodbank;


import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;


/**
 * The after-sales schema on H2 (the {@code h2} profile), which runs the same migrations, V12_1's H2 currency check
 * included.
 */
@SpringBootTest
@ActiveProfiles("h2")
class AfterSalesSchemaH2Tests extends AbstractAfterSalesSchemaTests {
}
