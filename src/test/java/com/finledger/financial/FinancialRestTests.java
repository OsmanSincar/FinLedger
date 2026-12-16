package com.finledger.financial;

import java.util.Optional;
import java.util.UUID;

import com.finledger.financial.api.FinancialApi;
import com.finledger.financial.api.FinancialApiErrors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authorization.method.AuthorizationManagerBeforeMethodInterceptor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FinancialRestTests extends FinancialFixture {
    private MockMvc mvc;

    @BeforeEach
    void web() {
        var access = new FinancialAccess(sql, Optional.of(identity::get));
        var audit = new FinancialAudit(sql, metrics);
        var queries = new FinancialQueries(sql, new FinancialWork(sql, access, audit, metrics), access);
        var proxy = new ProxyFactory(new FinancialApi(accounts, post, queries, reconciliation));
        proxy.addAdvisor(AuthorizationManagerBeforeMethodInterceptor.preAuthorize());
        mvc = MockMvcBuilders.standaloneSetup(proxy.getProxy()).setControllerAdvice(new FinancialApiErrors()).build();
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    private void as(UUID user, String role) {
        identity.set(user);
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(user, null, "ROLE_" + role));
    }

    @Test
    void accountContractsAndValidation() throws Exception {
        as(u1, "CUSTOMER");
        mvc.perform(post("/api/v1/accounts").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"CUSTOMER_SAVINGS\",\"currency\":\"EUR\"}"))
                .andExpect(status().isCreated()).andExpect(header().exists("Location"));
        mvc.perform(get("/api/v1/accounts/{id}", a)).andExpect(status().isOk())
                .andExpect(jsonPath("$.balance.amount").value("0.00")).andExpect(jsonPath("$.userId").doesNotExist());
        mvc.perform(get("/api/v1/accounts/{id}/balance", a)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/accounts/{id}", b)).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/accounts").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(get("/api/v1/accounts/not-a-uuid")).andExpect(status().isBadRequest());
        var freeze = patch("/api/v1/accounts/{id}/status", a).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"FROZEN\"}");
        mvc.perform(freeze).andExpect(status().isForbidden());
        as(admin, "ADMIN");
        mvc.perform(freeze).andExpect(status().isNoContent());
        mvc.perform(freeze).andExpect(status().isConflict());
    }

    @Test
    void postingHeadersReplayAndHistory() throws Exception {
        fund(a, "50");
        as(u1, "CUSTOMER");
        String request = """
                {"sourceAccountId":"%s","destinationAccountId":"%s","money":{"amount":"10.0","currency":"USD"}}
                """.formatted(a,b);
        mvc.perform(post("/api/v1/transfers").contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isBadRequest());
        mvc.perform(transferRequest("two words", request)).andExpect(status().isBadRequest());
        mvc.perform(transferRequest("precision", request.replace("10.0","10.001"))).andExpect(status().isBadRequest());
        String location = mvc.perform(transferRequest("once", request)).andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("Location");
        mvc.perform(transferRequest("once", request.replace("10.0","10.000"))).andExpect(status().isCreated())
                .andExpect(header().string("Location", location));
        mvc.perform(transferRequest("once", request.replace("10.0","20.00"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_CONFLICT"));
        mvc.perform(transferRequest("poor", request.replace("10.0","999.00"))).andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));
        mvc.perform(get(location)).andExpect(status().isOk()).andExpect(jsonPath("$.amount.amount").value("10.00"))
                .andExpect(jsonPath("$.initiatedByUserId").doesNotExist());
        mvc.perform(get("/api/v1/accounts/{id}/transactions", a).param("limit","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.items.length()").value(1));
        mvc.perform(get("/api/v1/accounts/{id}/transactions", a).param("limit","100")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/accounts/{id}/transactions", a).param("limit","0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/accounts/{id}/transactions", a).param("limit","99").param("offset","100000"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.hasMore").value(false))
                .andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/v1/accounts/{id}/transactions", a).param("offset","100001")).andExpect(status().isBadRequest());
        assertThat(metrics.get("financial.idempotency").tag("outcome","replay").counter().count()).isEqualTo(1);
        assertThat(metrics.get("financial.idempotency").tag("outcome","conflict").counter().count()).isEqualTo(1);
        assertThat(metrics.get("financial.operations").tags("operation","TRANSFER","outcome","insufficient_funds")
                .counter().count()).isEqualTo(1);
        assertThat(metrics.get("financial.transaction.duration").tags("operation","TRANSFER","outcome","success")
                .timer().count()).isEqualTo(2);
        mvc.perform(get("/api/v1/accounts/{id}/transactions", a).param("offset","-1")).andExpect(status().isBadRequest());
        assertThat(count("select count(*) from financial_transactions where status='POSTED' and transaction_type='TRANSFER'")).isOne();
        balance(a,"40");
        balance(b,"10");
        as(u2, "CUSTOMER");
        mvc.perform(get(location)).andExpect(status().isOk());
        as(user("CUSTOMER"), "CUSTOMER");
        mvc.perform(get(location)).andExpect(status().isNotFound());
        as(admin, "ADMIN");
        mvc.perform(post(location + "/reversals").header("Idempotency-Key", "undo")).andExpect(status().isCreated());
        balance(a,"50");
        balance(b,"0");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder transferRequest(String key, String body) {
        return post("/api/v1/transfers").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    @Test
    void malformedInputsAndReconciliationPageErrors() throws Exception {
        as(u1, "CUSTOMER");
        for (String amount : new String[]{"0","-1","NaN","1e2","1000000000000000","0.001"}) {
            String body = """
                    {"sourceAccountId":"%s","destinationAccountId":"%s","money":{"amount":"%s","currency":"USD"}}
                    """.formatted(a,b,amount);
            mvc.perform(transferRequest("invalid", body)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        mvc.perform(transferRequest("bad-json", "{password-or-token"))
                .andExpect(status().isBadRequest()).andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain("password-or-token", "JsonParseException"));
        mvc.perform(get("/api/v1/transactions/not-a-uuid")).andExpect(status().isBadRequest());
        as(admin, "ADMIN");
        mvc.perform(get("/api/v1/reconciliation/runs").param("limit","100")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/reconciliation/runs").param("limit","99").param("offset","100000"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/v1/reconciliation/runs/{id}", UUID.randomUUID())).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/transactions/{id}/reversals", UUID.randomUUID()).header("Idempotency-Key","missing"))
                .andExpect(status().isNotFound());
    }

    @Test
    void unavailablePostingReturnsSanitized503() throws Exception {
        fund(a, "50");
        owner.execute("""
                create function ledger.rest_test_timeout() returns trigger language plpgsql as $$
                begin
                    raise exception 'private SQL diagnostics' using errcode = '55P03';
                end $$
                """);
        owner.execute("""
                create trigger rest_test_timeout before insert on ledger.ledger_entries
                for each row execute function ledger.rest_test_timeout()
                """);
        as(u1, "CUSTOMER");
        String body = """
                {"sourceAccountId":"%s","destinationAccountId":"%s","money":{"amount":"10","currency":"USD"}}
                """.formatted(a,b);
        mvc.perform(transferRequest("retry-later", body)).andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After","1")).andExpect(jsonPath("$.code").value("UNAVAILABLE"))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain("private SQL diagnostics", "55P03"));
        assertThat(count("select count(*) from idempotency_keys where idempotency_key='retry-later'")).isZero();
        balance(a,"50");
        balance(b,"0");
    }

    @Test
    void privilegedFundingAndReconciliation() throws Exception {
        String amount = "{\"amount\":\"4\",\"currency\":\"USD\"}";
        as(u1, "CUSTOMER");
        mvc.perform(post("/api/v1/accounts/{id}/deposits", a).header("Idempotency-Key","deposit")
                        .contentType(MediaType.APPLICATION_JSON).content(amount)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/reconciliation/runs")).andExpect(status().isForbidden());
        as(admin, "ADMIN");
        for (String operation : new String[]{"opening-funding","deposits","withdrawals"}) {
            mvc.perform(post("/api/v1/accounts/{id}/" + operation, a).header("Idempotency-Key",operation)
                            .contentType(MediaType.APPLICATION_JSON).content(amount)).andExpect(status().isCreated());
        }
        mvc.perform(post("/api/v1/accounts/{id}/deposits", UUID.randomUUID()).header("Idempotency-Key","missing")
                        .contentType(MediaType.APPLICATION_JSON).content(amount)).andExpect(status().isNotFound());
        balance(a,"4");
        as(user("AUDITOR"), "AUDITOR");
        String run = mvc.perform(post("/api/v1/reconciliation/runs")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("MATCHED")).andReturn().getResponse().getHeader("Location");
        mvc.perform(get(run)).andExpect(status().isOk()).andExpect(jsonPath("$.triggeredBy").doesNotExist());
        mvc.perform(get("/api/v1/reconciliation/runs").param("limit","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1));
    }
}
