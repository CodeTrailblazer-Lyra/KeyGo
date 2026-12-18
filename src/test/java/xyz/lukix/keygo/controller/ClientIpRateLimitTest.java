package xyz.lukix.keygo.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import xyz.lukix.keygo.common.AppConstants;
import xyz.lukix.keygo.entity.ActivationLog;
import xyz.lukix.keygo.repository.ActivationLogRepository;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B3 限流 IP 伪造修复的端到端验证（test profile 默认 trusted-proxy-count=0）：
 * <ul>
 *   <li>每次核销请求都伪造不同的 X-Forwarded-For，限流仍按 remoteAddr 聚合，无法绕过；</li>
 *   <li>写入核销审计日志的 IP 同样取 remoteAddr，不落伪造值。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ClientIpRateLimitTest {

    private static final String REAL_IP = "198.51.100.88";
    private static final String DEVICE_ID = "spoof-dev";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ActivationLogRepository activationLogRepository;

    @Test
    void redeemRateLimitAndAuditIpIgnoreSpoofedForwardedFor() throws Exception {
        for (int i = 0; i < AppConstants.REDEEM_LIMIT + 1; i++) {
            int n = i;
            MvcResult result = mockMvc.perform(post("/api/v1/codes/redeem")
                            .with(request -> {
                                request.setRemoteAddr(REAL_IP);
                                return request;
                            })
                            .header("X-Forwarded-For", "203.0.113." + (n + 1))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"code\":\"spoof-code-" + n + "\",\"deviceId\":\"" + DEVICE_ID + "\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            String body = result.getResponse().getContentAsString();
            if (i < AppConstants.REDEEM_LIMIT) {
                assertTrue(body.contains("\"code\":400"),
                        "第 " + (i + 1) + " 次应正常进入核销逻辑（无效码返回 400），实际: " + body);
            } else {
                assertTrue(body.contains("\"code\":429"),
                        "伪造 X-Forwarded-For 不应绕过限流，实际: " + body);
            }
        }

        // 审计日志异步写入：等待 15 条记录落库（第 16 次已被限流，不进入核销/审计）
        List<ActivationLog> logs = awaitAuditLogs();
        assertEquals(AppConstants.REDEEM_LIMIT, logs.size(), "被限流的请求不应写入审计日志");
        for (ActivationLog log : logs) {
            assertEquals(REAL_IP, log.getIp(), "审计日志 IP 必须为 remoteAddr，而非伪造的 X-Forwarded-For");
        }
    }

    private List<ActivationLog> awaitAuditLogs() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (true) {
            List<ActivationLog> matched = activationLogRepository.findAll().stream()
                    .filter(l -> DEVICE_ID.equals(l.getDeviceId()))
                    .toList();
            if (matched.size() >= AppConstants.REDEEM_LIMIT || System.currentTimeMillis() > deadline) {
                return matched;
            }
            Thread.sleep(25);
        }
    }
}
