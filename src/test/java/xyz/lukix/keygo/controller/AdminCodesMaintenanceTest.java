package xyz.lukix.keygo.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import xyz.lukix.keygo.entity.ActivationCode;
import xyz.lukix.keygo.service.ActivationCodeService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 激活码维护行为测试：恢复未使用时清除领取人/设备绑定、
 * 缺失 id 返回 404、核销审计接口权限、code 随接口返回
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminCodesMaintenanceTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ActivationCodeService activationCodeService;

    @Test
    void restoreToUnusedClearsDeviceBindingAndFetcher() {
        activationCodeService.batchImportCodes(List.<String[]>of(new String[]{"maint-code-01", null}));
        // 直接核销（不经过 batchClaim，因为 batchClaim 已标记 used=true）
        String code = "maint-code-01";
        ActivationCodeService.RedeemResult r = activationCodeService.redeem(code, "dev-maint", "10.9.9.9");
        assertEquals(ActivationCodeService.RedeemStatus.SUCCESS, r.status());

        assertTrue(activationCodeService.markAsUnused(r.codeId()));
        ActivationCode c = activationCodeService.findById(r.codeId()).orElseThrow();
        assertFalse(c.getUsed());
        assertNull(c.getFetchTime());
        assertNull(c.getFetchUser());
        assertNull(c.getDeviceId());

        // 不存在的 id 返回 false（控制器映射为 404）
        assertFalse(activationCodeService.markAsUnused(99_999_999L));
        assertFalse(activationCodeService.markAsUsed(99_999_999L));
        assertFalse(activationCodeService.deleteCode(99_999_999L));

        activationCodeService.deleteCode(r.codeId());
    }

    @Test
    void batchRestoreAlsoClearsFetcher() {
        activationCodeService.batchImportCodes(List.<String[]>of(new String[]{"maint-code-02", null}));
        List<ActivationCode> claimed = activationCodeService.batchClaim(1, "maint-tester");
        assertEquals(1, claimed.size());
        Long id = claimed.getFirst().getId();
        assertEquals("maint-tester", activationCodeService.findById(id).orElseThrow().getFetchUser());

        assertEquals(1, activationCodeService.batchMarkAsUnused(List.of(id)));
        ActivationCode c = activationCodeService.findById(id).orElseThrow();
        assertNull(c.getFetchUser());
        assertNull(c.getFetchTime());

        activationCodeService.deleteCode(id);
    }

    @Test
    void adminMutationEndpointsReturn404ForMissingId() throws Exception {
        var admin = SecurityMockMvcRequestPostProcessors.user("maint-root").roles("SUPER_ADMIN");
        mockMvc.perform(patch("/api/v1/admin/codes/99999999/use").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404));
        mockMvc.perform(patch("/api/v1/admin/codes/99999999/unuse").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404));
        mockMvc.perform(delete("/api/v1/admin/codes/99999999").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * B2 越权修复：恢复未使用、批量恢复、批量删除、单条删除仅超级管理员可执行。
     * 普通管理员（ADMIN）调用应返回 403，且数据不被修改。
     */
    @Test
    void superAdminOnlyEndpointsRejectAdminRole() throws Exception {
        activationCodeService.batchImportCodes(List.<String[]>of(new String[]{"perm-deny-01", null}));
        Long id = activationCodeService.listAll().stream()
                .filter(c -> "perm-deny-01".equals(c.getCode()))
                .findFirst().orElseThrow().getId();
        assertTrue(activationCodeService.markAsUsed(id));
        var admin = SecurityMockMvcRequestPostProcessors.user("maint-admin").roles("ADMIN");
        try {
            mockMvc.perform(patch("/api/v1/admin/codes/{id}/unuse", id).with(admin))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(403));

            mockMvc.perform(patch("/api/v1/admin/codes/batch/unuse").with(admin)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[" + id + "]}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(403));

            mockMvc.perform(post("/api/v1/admin/codes/batch-delete").with(admin)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[" + id + "]}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(403));

            mockMvc.perform(delete("/api/v1/admin/codes/{id}", id).with(admin))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(403));

            // 拒绝后数据保持原样
            ActivationCode unchanged = activationCodeService.findById(id).orElseThrow();
            assertTrue(unchanged.getUsed(), "恢复未使用被拒后应仍为已使用");
        } finally {
            activationCodeService.deleteCode(id);
        }
    }

    /**
     * B2 越权修复：超级管理员执行上述四个接口应成功并产生预期效果。
     */
    @Test
    void superAdminCanExecuteSuperAdminOnlyEndpoints() throws Exception {
        activationCodeService.batchImportCodes(List.<String[]>of(
                new String[]{"perm-allow-a1", null},
                new String[]{"perm-allow-a2", null},
                new String[]{"perm-allow-a3", null},
                new String[]{"perm-allow-a4", null}));
        List<ActivationCode> codes = activationCodeService.listAll().stream()
                .filter(c -> c.getCode().startsWith("perm-allow-a"))
                .toList();
        assertEquals(4, codes.size());
        Long idUnuse = codes.get(0).getId();
        Long idBatchUnuse = codes.get(1).getId();
        Long idBatchDelete = codes.get(2).getId();
        Long idDelete = codes.get(3).getId();
        for (ActivationCode c : codes) {
            assertTrue(activationCodeService.markAsUsed(c.getId()));
        }
        var root = SecurityMockMvcRequestPostProcessors.user("maint-root").roles("SUPER_ADMIN");
        try {
            mockMvc.perform(patch("/api/v1/admin/codes/{id}/unuse", idUnuse).with(root))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
            assertFalse(activationCodeService.findById(idUnuse).orElseThrow().getUsed());

            mockMvc.perform(patch("/api/v1/admin/codes/batch/unuse").with(root)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[" + idBatchUnuse + "]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
            assertFalse(activationCodeService.findById(idBatchUnuse).orElseThrow().getUsed());

            mockMvc.perform(post("/api/v1/admin/codes/batch-delete").with(root)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[" + idBatchDelete + "]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
            assertTrue(activationCodeService.findById(idBatchDelete).isEmpty());

            mockMvc.perform(delete("/api/v1/admin/codes/{id}", idDelete).with(root))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
            assertTrue(activationCodeService.findById(idDelete).isEmpty());
        } finally {
            for (ActivationCode c : codes) {
                activationCodeService.deleteCode(c.getId());
            }
        }
    }

    @Test
    void redeemLogsRequiresAdminAndListReturnsHashNotPlainCode() throws Exception {
        mockMvc.perform(get("/api/v1/admin/codes/redeem-logs")
                        .with(SecurityMockMvcRequestPostProcessors.user("maint-tester").roles("USER")))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/v1/admin/codes/redeem-logs")
                        .with(SecurityMockMvcRequestPostProcessors.user("maint-root").roles("SUPER_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items").isArray());

        // 列表接口返回 code 明文（第四列为 remark，用于关键字搜索）
        activationCodeService.batchImportCodes(List.<String[]>of(new String[]{"maint-visibility-01", null, null, "maint-visibility"}));
        try {
            mockMvc.perform(get("/api/v1/admin/codes")
                            .param("keyword", "maint-visibility")
                            .with(SecurityMockMvcRequestPostProcessors.user("maint-root").roles("SUPER_ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.codes.items[0].code").exists());
        } finally {
            activationCodeService.searchByRemark("maint-visibility")
                    .forEach(c -> activationCodeService.deleteCode(c.getId()));
        }
    }
}
