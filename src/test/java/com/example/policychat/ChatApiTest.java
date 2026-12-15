package com.example.policychat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {"usage.file=", "desk.namespace=test-${random.uuid}", "ai.provider=local", "ai.mode=optimized", "ai.requests-per-minute=4",
        "ai.budget.max-daily-cost-per-user=1",
        "ai.pricing.input-cost-per-1k-tokens=0.20", "ai.pricing.output-cost-per-1k-tokens=0.80"})
@AutoConfigureMockMvc
class ChatApiTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PolicyIndex index;

    @Test
    void retrievesRelevantPoliciesAcrossParaphrases() {
        assertThat(index.search("How much is a domestic hotel per night?", java.util.List.of(), 5))
                .first().satisfies(hit -> {
                    assertThat(hit.chunk().source()).isEqualTo("Travel_Policy.txt");
                    assertThat(hit.chunk().text()).contains("6,000");
                });
    }

    @Test
    void distinguishesWorkFromHomeEligibilityApprovalAndCoreHours() throws Exception {
        String ip = "192.0.2.16";
        for (String question : new String[] {
                "Am I eligible to work from home?",
                "Can you tell me if I’m eligible to work from home?",
                "Who approves work from home?"
        }) {
            mvc.perform(chat(ip, null, question))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.answer").value(containsString("up to 2 working days per week")))
                    .andExpect(jsonPath("$.answer").value(containsString("business and manager approval")))
                    .andExpect(jsonPath("$.sources").value(hasItem("Work_From_Home_Policy.txt")));
        }
        mvc.perform(chat(ip, null, "What are the work-from-home core hours?"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value(containsString("10:00 AM to 5:00 PM")));
    }

    @Test
    void answersWithSourcesTracksUsageAndClearsConversation() throws Exception {
        String created = mvc.perform(post("/api/conversations").contentType(MediaType.APPLICATION_JSON)
                .content("{}").with(request -> {
                    request.setRemoteAddr("192.0.2.11");
                    return request;
                })).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = json.readTree(created).path("conversationId").asText();
        mvc.perform(chat("192.0.2.11", id, "How many annual leave days do I get?"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("24 working days")))
                .andExpect(jsonPath("$.sources").value(hasItem("Leave_Policy.txt")))
                .andExpect(jsonPath("$.usage.contextTokens").value(org.hamcrest.Matchers.greaterThan(0)))
                .andExpect(jsonPath("$.usage.historyTokens").value(0));
        mvc.perform(chat("192.0.2.11", id, "And how many can I carry forward?"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("Up to 5")))
                .andExpect(jsonPath("$.usage.historyTokens").value(org.hamcrest.Matchers.greaterThan(0)));
        mvc.perform(get("/api/conversations/{id}", id).with(request -> {
                    request.setRemoteAddr("192.0.2.99");
                    return request;
                })).andExpect(status().isNotFound());
        mvc.perform(get("/api/conversations/{id}", id).with(request -> {
                    request.setRemoteAddr("192.0.2.11");
                    return request;
                })).andExpect(status().isOk()).andExpect(jsonPath("$.turns.length()").value(2));
        mvc.perform(get("/api/usage").with(request -> {
                    request.setRemoteAddr("192.0.2.11");
                    return request;
                })).andExpect(status().isOk())
                .andExpect(jsonPath("$.modelCalls").value(2))
                .andExpect(jsonPath("$.requests").value(2));
        mvc.perform(delete("/api/conversations/{id}", id).with(request -> {
                    request.setRemoteAddr("192.0.2.11");
                    return request;
                })).andExpect(status().isNoContent());
        mvc.perform(chat("192.0.2.11", id, "What are the leave rules?")).andExpect(status().isNotFound());
    }

    @Test
    void refusesUnsupportedQuestionsWithoutSendingAnyTokens() throws Exception {
        mvc.perform(chat("192.0.2.12", null, "What is the CEO's salary?"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value(ChatService.NOT_FOUND))
                .andExpect(jsonPath("$.sources").isEmpty())
                .andExpect(jsonPath("$.usage.totalTokens").value(0));
    }

    @Test
    void enforcesRateLimitsByIpWithoutTrustingForwardingHeaders() throws Exception {
        for (int i = 0; i < 4; i++) {
            mvc.perform(chat("192.0.2.13", null, "What is the company's revenue?"))
                    .andExpect(status().isOk());
        }
        mvc.perform(chat("192.0.2.13", null, "What is the company's revenue?")
                        .header("X-Forwarded-For", "192.0.2.55"))
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("rate_limit"));
        mvc.perform(chat("192.0.2.14", null, "What is the company's revenue?"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/usage").with(request -> {
                    request.setRemoteAddr("192.0.2.13");
                    return request;
                })).andExpect(status().isOk())
                .andExpect(jsonPath("$.requests").value(5))
                .andExpect(jsonPath("$.rateLimited").value(1))
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void validatesRequestsAndServesTheUi() throws Exception {
        mvc.perform(chat("192.0.2.15", null, "  ")).andExpect(status().isBadRequest());
        mvc.perform(chat("192.0.2.15", "bad-id", "What is the leave policy?"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/")).andExpect(status().isOk());
    }

    @Test
    void refusesMisleadingMatchesBeforeSpendingTokens() throws Exception {
        for (String question : java.util.List.of("How many maternity leave days are provided?",
                "What is the international hotel reimbursement limit?",
                "How many annual leave days does the CEO get?", "What is the sick leave payout rate?")) {
            mvc.perform(chat("192.0.2.20", null, question))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.sources").isEmpty())
                    .andExpect(jsonPath("$.answer").value(ChatService.NOT_FOUND))
                    .andExpect(jsonPath("$.usage.totalTokens").value(0));
        }
    }

    private MockHttpServletRequestBuilder chat(String address, String id, String question) throws Exception {
        var payload = json.createObjectNode().put("message", question);
        if (id != null) {
            payload.put("conversationId", id);
        }
        return post("/api/chat").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(payload)).with(request -> {
                    request.setRemoteAddr(address);
                    return request;
                });
    }
}
