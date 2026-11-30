package com.finguard.backend.idempotency;

import com.finguard.backend.common.idempotency.web.IdempotencyFilter;
import com.finguard.backend.privacy.service.PrivacyService;
import com.finguard.backend.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * What the idempotency cache must never do: keep secrets or whole exports, outlive a deleted account, freeze a key on a
 * transient failure or a crashed request, buffer unbounded bodies, or apply outside the documented creation endpoints.
 */
class IdempotencyHardeningTest extends IntegrationTest {

    private static final Map<String, Object> COFFEE =
            Map.of("title", "Coffee", "amount", 120.00, "type", "EXPENSE", "date", "2026-05-10");

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PrivacyService privacy;

    private String userId(TestUser user) {
        return jdbc.queryForObject("select id from users where email = ?", String.class, user.email());
    }

    private int storedKeys(String userId) {
        Integer count = jdbc.queryForObject("select count(*) from idempotency_keys where user_id = ?", Integer.class, userId);
        return count == null ? 0 : count;
    }

    private MockHttpServletRequestBuilder keyed(TestUser user, String url, String key, Object body) throws Exception {
        return as(user, post(url).contentType(MediaType.APPLICATION_JSON)
                .header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, key)
                .content(json(body)));
    }

    @Test
    void aPasswordBearingExportIsNeverCached() throws Exception {
        TestUser user = registerUser();

        mvc.perform(keyed(user, "/api/privacy/export", UUID.randomUUID().toString(), Map.of("password", PASSWORD)))
                .andExpect(status().isOk());

        assertThat(storedKeys(userId(user)))
                .as("neither the exported ledger nor a fast hash of the password may be stored")
                .isZero();
    }

    @Test
    void readRequestsAreNotCached() throws Exception {
        TestUser user = registerUser();

        mvc.perform(as(user, get("/api/transactions").header(IdempotencyFilter.IDEMPOTENCY_KEY_HEADER, "read-1")))
                .andExpect(status().isOk());

        assertThat(storedKeys(userId(user))).isZero();
    }

    @Test
    void accountDeletionRemovesCachedResponses() throws Exception {
        TestUser user = registerUser();
        String id = userId(user);
        mvc.perform(keyed(user, "/api/transactions", UUID.randomUUID().toString(), COFFEE)).andExpect(status().isCreated());
        assertThat(storedKeys(id)).isEqualTo(1);

        privacy.executeHardDelete(id, "TEST");

        assertThat(storedKeys(id)).as("cached responses hold the user's financial data").isZero();
    }

    @Test
    void aFailedRequestDoesNotFreezeTheKey() throws Exception {
        TestUser user = registerUser();
        Map<String, Object> budget = Map.of("yearMonth", "2026-05", "amount", 1000.00);
        String first = mvc.perform(as(user, post("/api/budgets").contentType(MediaType.APPLICATION_JSON).content(json(budget))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String key = UUID.randomUUID().toString();
        mvc.perform(keyed(user, "/api/budgets", key, budget)).andExpect(status().isConflict());

        mvc.perform(as(user, delete("/api/budgets/" + json.readTree(first).get("id").asText())))
                .andExpect(status().is2xxSuccessful());

        mvc.perform(keyed(user, "/api/budgets", key, budget)).andExpect(status().isCreated());
    }

    @Test
    void aClaimAbandonedByACrashedRequestIsReclaimed() throws Exception {
        TestUser user = registerUser();
        String key = UUID.randomUUID().toString();
        mvc.perform(keyed(user, "/api/transactions", key, COFFEE)).andExpect(status().isCreated());
        // Simulate a process that died mid-request ten minutes ago: still PROCESSING, no stored response.
        jdbc.update("update idempotency_keys set status = 'PROCESSING', response_status = null, response_body = null, "
                + "created_at = now() - interval '10 minutes' where idempotency_key = ?", key);

        mvc.perform(keyed(user, "/api/transactions", key, COFFEE)).andExpect(status().isCreated());
    }

    @Test
    void anOversizedKeyedBodyIsRejectedBeforeItIsStored() throws Exception {
        TestUser user = registerUser();
        Map<String, Object> huge = Map.of("title", "x".repeat(2 * 1024 * 1024), "amount", 1.00, "type", "EXPENSE");

        mvc.perform(keyed(user, "/api/transactions", "huge-1", huge)).andExpect(status().isPayloadTooLarge());

        assertThat(storedKeys(userId(user))).isZero();
    }

    @Test
    void goalContributionsAreProtectedAgainstDoubleSubmission() throws Exception {
        TestUser user = registerUser();
        String goal = mvc.perform(as(user, post("/api/goals").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("name", "Fund", "targetAmount", 5000.00)))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String url = "/api/goals/" + json.readTree(goal).get("id").asText() + "/contributions";
        String key = UUID.randomUUID().toString();

        mvc.perform(keyed(user, url, key, Map.of("amount", 100.00))).andExpect(status().is2xxSuccessful());
        mvc.perform(keyed(user, url, key, Map.of("amount", 100.00))).andExpect(status().is2xxSuccessful());

        Integer rows = jdbc.queryForObject("select count(*) from goal_contributions where user_id = ?", Integer.class, userId(user));
        assertThat(rows).isEqualTo(1);
    }
}
