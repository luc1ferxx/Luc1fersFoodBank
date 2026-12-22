package io.github.luc1ferxx.foodbank;


import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;


@SpringBootTest
@ActiveProfiles("h2")
class ProcessedEventDedupH2IntegrationTests extends AbstractProcessedEventDedupIntegrationTests {
}
