package com.example.policychat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"usage.file=", "desk.namespace=test-${random.uuid}", "ai.provider=local", "ai.budget.max-daily-tokens-per-user=100"})
@AutoConfigureMockMvc
class BudgetApiTest {
    @Autowired MockMvc mvc;

    @Test
    void budgetAndRateAreIndependent() throws Exception {
        for (int i = 0; i < 11; i++) {
            mvc.perform(post("/api/chat").contentType("application/json").content("""
                    {"message":"How many annual leave days do I get?"}
                    """)).andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.code").value(i < 10 ? "daily_budget" : "rate_limit"));
        }
        mvc.perform(get("/api/usage")).andExpect(jsonPath("$.budgetBlocked").value(10))
                .andExpect(jsonPath("$.rateLimited").value(1)).andExpect(jsonPath("$.modelCalls").value(0));
    }
}
