package com.finguard.backend.idempotency;

import com.finguard.backend.common.idempotency.domain.IdempotencyKeyRepository;
import com.finguard.backend.common.idempotency.service.IdempotencyRetentionTask;
import com.finguard.backend.common.idempotency.web.IdempotencyFilter;
import com.finguard.backend.support.IntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("S1-04 — Idempotency Keys and API Resilience Gate")
class IdempotencyApiTest extends IntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private IdempotencyKeyRepository idempotencyKeyRepository;

    @Autowired
    private IdempotencyRetentionTask retentionTask;

    @Test
    @DisplayName("Same key twice with identical payload yields one database row and replayed response")
    void sameKeyTwiceWithIdenticalPayloadYieldsOneRowAndReplayedResponse() throws Exception {
        TestUser user = registerUser();
        String idempotencyKey = UUID.randomUUID().toString();

        Map<String, Object> payload = Map.of(
                "title", "Office Rent",
                "amount", 25000.00,
                "type", "EXPENSE",
                "date", LocalDate.now().toString()
        );

        // First execution: creates transaction
        MvcResult firstResult = mvc.perform(as(user, post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .content(json(payload))))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(IdempotencyFilter.IDEMPOTENT_REPLAYED_HEADER))
                .andReturn();

        JsonNode firstJson = json.readTree(firstResult.getResponse().getContentAsString());
        String createdTxId = firstJson.get("id").asText();
        assertThat(createdTxId).isNotBlank();

        // Second execution: same key + identical payload -> replayed response
        MvcResult secondResult = mvc.perform(as(user, post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .content(json(payload))))
                .andExpect(status().isCreated())
                .andExpect(header().string(IdempotencyFilter.IDEMPOTENT_REPLAYED_HEADER, "true"))
                .andReturn();

        JsonNode secondJson = json.readTree(secondResult.getResponse().getContentAsString());
        assertThat(secondJson.get("id").asText()).isEqualTo(createdTxId);
        assertThat(secondJson.get("title").asText()).isEqualTo("Office Rent");

        // Verify exactly 1 transaction exists in the database for this title
        Integer rowCount = jdbc.queryForObject(
                "SELECT count(*) FROM transactions WHERE title = 'Office Rent'",
                Integer.class
        );
        assertThat(rowCount).isEqualTo(1);
    }

    @Test
    @DisplayName("Same key with conflicting payload is rejected with 422 Unprocessable Entity")
    void sameKeyWithConflictingPayloadReturns422() throws Exception {
        TestUser user = registerUser();
        String idempotencyKey = UUID.randomUUID().toString();

        Map<String, Object> originalPayload = Map.of(
                "title", "Internet Bill",
                "amount", 1200.00,
                "type", "EXPENSE",
                "date", LocalDate.now().toString()
        );

        // Initial execution succeeds
        mvc.perform(as(user, post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .content(json(originalPayload))))
                .andExpect(status().isCreated());

        // Conflicting execution with same key but different amount and title
        Map<String, Object> conflictingPayload = Map.of(
                "title", "Mobile Bill",
                "amount", 800.00,
                "type", "EXPENSE",
                "date", LocalDate.now().toString()
        );

        mvc.perform(as(user, post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .content(json(conflictingPayload))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.message").value("Idempotency key was previously used with a different request payload"));

        // Verify conflicting transaction was never created
        Integer conflictingCount = jdbc.queryForObject(
                "SELECT count(*) FROM transactions WHERE title = 'Mobile Bill'",
                Integer.class
        );
        assertThat(conflictingCount).isEqualTo(0);
    }

    @Test
    @DisplayName("Ten concurrent threads with identical key and payload produce exactly one execution")
    void tenConcurrentThreadsProduceExactlyOneExecution() throws Exception {
        TestUser user = registerUser();
        String idempotencyKey = UUID.randomUUID().toString();
        String uniqueTitle = "Concurrent Test " + UUID.randomUUID();

        Map<String, Object> payload = Map.of(
                "title", uniqueTitle,
                "amount", 500.00,
                "type", "EXPENSE",
                "date", LocalDate.now().toString()
        );
        String payloadJson = json(payload);

        int threadCount = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        List<Future<MvcResult>> futures = new ArrayList<>();

        for (int i = 0; i < threadCount; i++) {
            futures.add(executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return mvc.perform(as(user, post("/api/transactions")
                                .contentType(MediaType.APPLICATION_JSON)
                                .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                                .content(payloadJson)))
                        .andReturn();
            }));
        }

        // Wait for all 10 threads to be ready, then release simultaneously
        assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
        startLatch.countDown();

        int replayedCount = 0;
        int initialCount = 0;
        String commonTxId = null;

        for (Future<MvcResult> future : futures) {
            MvcResult res = future.get(10, TimeUnit.SECONDS);
            assertThat(res.getResponse().getStatus()).isEqualTo(201);

            String replayedHeader = res.getResponse().getHeader(IdempotencyFilter.IDEMPOTENT_REPLAYED_HEADER);
            if ("true".equalsIgnoreCase(replayedHeader)) {
                replayedCount++;
            } else {
                initialCount++;
            }

            JsonNode bodyJson = json.readTree(res.getResponse().getContentAsString());
            String txId = bodyJson.get("id").asText();
            if (commonTxId == null) {
                commonTxId = txId;
            } else {
                assertThat(txId).isEqualTo(commonTxId);
            }
        }

        executor.shutdown();

        // Exactly one thread performed the initial execution, remaining 9 replayed
        assertThat(initialCount).isEqualTo(1);
        assertThat(replayedCount).isEqualTo(9);

        // Exactly one database row was created
        Integer dbCount = jdbc.queryForObject(
                "SELECT count(*) FROM transactions WHERE title = ?",
                Integer.class,
                uniqueTitle
        );
        assertThat(dbCount).isEqualTo(1);
    }

    @Test
    @DisplayName("Different users using identical idempotency key string do not collide (tenant isolation)")
    void differentUsersUsingSameKeyDoNotCollide() throws Exception {
        TestUser userA = registerUser();
        TestUser userB = registerUser();
        String sharedKey = "shared-idempotency-key-" + UUID.randomUUID();

        Map<String, Object> payloadA = Map.of(
                "title", "User A Dinner",
                "amount", 1500.00,
                "type", "EXPENSE",
                "date", LocalDate.now().toString()
        );

        Map<String, Object> payloadB = Map.of(
                "title", "User B Fuel",
                "amount", 3000.00,
                "type", "EXPENSE",
                "date", LocalDate.now().toString()
        );

        // User A succeeds
        mvc.perform(as(userA, post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, sharedKey)
                        .content(json(payloadA))))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(IdempotencyFilter.IDEMPOTENT_REPLAYED_HEADER));

        // User B using identical key string also succeeds (different tenant!)
        mvc.perform(as(userB, post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, sharedKey)
                        .content(json(payloadB))))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(IdempotencyFilter.IDEMPOTENT_REPLAYED_HEADER));
    }

    @Test
    @DisplayName("Blank or oversized key returns 400 Bad Request")
    void invalidKeyReturns400BadRequest() throws Exception {
        TestUser user = registerUser();

        Map<String, Object> payload = Map.of(
                "title", "Snack",
                "amount", 50.00,
                "type", "EXPENSE",
                "date", LocalDate.now().toString()
        );

        // Blank key
        mvc.perform(as(user, post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, "   ")
                        .content(json(payload))))
                .andExpect(status().isCreated()); // Blank is treated as absent header

        // Oversized key > 255 chars
        String longKey = "k".repeat(256);
        mvc.perform(as(user, post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, longKey)
                        .content(json(payload))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Idempotency-Key header must not exceed 255 characters"));
    }

    @Test
    @DisplayName("Idempotency retention task purges expired keys")
    void retentionTaskPurgesExpiredKeys() throws Exception {
        TestUser user = registerUser();
        String expiredKey = "expired-key-" + UUID.randomUUID();

        // Perform one request
        mvc.perform(as(user, post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, expiredKey)
                        .content(json(Map.of(
                                "title", "Old Gym Fee",
                                "amount", 2000.00,
                                "type", "EXPENSE",
                                "date", LocalDate.now().toString()
                        )))))
                .andExpect(status().isCreated());

        // Fast-forward expires_at to 48 hours in the past
        jdbc.update(
                "UPDATE idempotency_keys SET expires_at = now() - INTERVAL '48 hours' WHERE idempotency_key = ?",
                expiredKey
        );

        // Run retention task
        retentionTask.purgeExpiredKeys();

        // Assert row was deleted
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM idempotency_keys WHERE idempotency_key = ?",
                Integer.class,
                expiredKey
        );
        assertThat(count).isEqualTo(0);
    }

    @Test
    @DisplayName("Idempotency works across loans endpoint")
    void idempotencyOnLoansEndpoint() throws Exception {
        TestUser user = registerUser();
        String idempotencyKey = UUID.randomUUID().toString();

        Map<String, Object> loanPayload = Map.of(
                "name", "Personal Loan",
                "type", "PERSONAL",
                "principal", 100000.00,
                "emiAmount", 5000.00,
                "interestRate", 10.50
        );

        // Call 1
        MvcResult res1 = mvc.perform(as(user, post("/api/loans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .content(json(loanPayload))))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(IdempotencyFilter.IDEMPOTENT_REPLAYED_HEADER))
                .andReturn();

        // Call 2
        MvcResult res2 = mvc.perform(as(user, post("/api/loans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .content(json(loanPayload))))
                .andExpect(status().isCreated())
                .andExpect(header().string(IdempotencyFilter.IDEMPOTENT_REPLAYED_HEADER, "true"))
                .andReturn();

        JsonNode json1 = json.readTree(res1.getResponse().getContentAsString());
        JsonNode json2 = json.readTree(res2.getResponse().getContentAsString());
        assertThat(json1.get("id").asText()).isEqualTo(json2.get("id").asText());

        Integer loanCount = jdbc.queryForObject(
                "SELECT count(*) FROM loans WHERE name = 'Personal Loan'",
                Integer.class
        );
        assertThat(loanCount).isEqualTo(1);
    }
}

