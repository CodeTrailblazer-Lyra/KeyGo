package xyz.lukix.keygo.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import xyz.lukix.keygo.common.OfficialCheckStatus;
import xyz.lukix.keygo.entity.ActivationCode;
import xyz.lukix.keygo.repository.ActivationCodeRepository;
import xyz.lukix.keygo.service.ActivationCodeService;

import java.time.LocalDateTime;
import java.util.List;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.hasKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 管理端官方验证 JSON 契约测试：锁定前端消费的字段名与状态枚举。
 * <p>
 * 覆盖列表接口（CodeResponse.official）与单码验证接口（POST /{id}/official-check），
 * 防止 Jackson 序列化细节（如布尔 record 组件命名）与枚举文案发生漂移。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OfficialStatusContractTest {

    private static final String REMARK = "official-contract";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ActivationCodeService activationCodeService;

    @Autowired
    private ActivationCodeRepository activationCodeRepository;

    @Test
    void officialStatusJsonFieldsAndStatusEnumAreStable() throws Exception {
        activationCodeService.batchImportCodes(List.<String[]>of(
                new String[]{"contract-official-01", null, null, REMARK}));
        ActivationCode created = activationCodeService.searchByRemark(REMARK).stream()
                .filter(c -> "contract-official-01".equals(c.getCode()))
                .findFirst().orElseThrow();
        Long id = created.getId();
        var root = SecurityMockMvcRequestPostProcessors.user("contract-root").roles("SUPER_ADMIN");

        try {
            // 1) 从未验证：status=NEVER_CHECKED，文案"未验证"
            mockMvc.perform(get("/api/v1/admin/codes").param("keyword", REMARK).with(root))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.codes.items[0].official").value(allOf(
                            hasKey("useStatus"), hasKey("useStatusText"), hasKey("useTime"),
                            hasKey("product"), hasKey("device"), hasKey("officialCode"),
                            hasKey("checkedAt"), hasKey("status"), hasKey("authoLimit"),
                            hasKey("authoStatus"), hasKey("fixedYears"), hasKey("fixedMonths"),
                            hasKey("fixedDays"), hasKey("fixedActiveTime"), hasKey("fixedOverdueTime"),
                            hasKey("serviceStartTime"), hasKey("authoMode"), hasKey("deviceBrand"),
                            hasKey("isBatchOfflineActiveCode"))))
                    .andExpect(jsonPath("$.data.codes.items[0].official.status").value("NEVER_CHECKED"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.useStatusText").value("未验证"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.checkedAt").doesNotExist());

            // 2) 非 UOS 码单码验证：不发请求，直接返回 NON_UOS 标记（新协议本地判定）
            mockMvc.perform(post("/api/v1/admin/codes/{id}/official-check", id).with(root))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.official.status").value("NON_UOS"))
                    .andExpect(jsonPath("$.data.official.useStatusText").value("非 UOS 码格式"))
                    .andExpect(jsonPath("$.data.official.checkedAt").exists());

            // 3) 回填官方授权详情 + USED 状态后，列表接口完整透出新字段
            ActivationCode entity = activationCodeRepository.findById(id).orElseThrow();
            entity.setOfficialStatus(OfficialCheckStatus.USED);
            entity.setOfficialCode(0);
            entity.setOfficialUseStatus(1);
            entity.setOfficialUseTime(LocalDateTime.of(2026, 11, 1, 8, 30));
            entity.setOfficialProduct("统信桌面操作系统 V20 专业版 全架构");
            entity.setOfficialDevice("联想 / ThinkPad X1");
            entity.setOfficialCheckedAt(LocalDateTime.of(2026, 11, 8, 10, 0));
            entity.setOfficialAuthoLimit(2);
            entity.setOfficialAuthoStatus(2);
            entity.setOfficialFixedYears(1);
            entity.setOfficialFixedMonths(0);
            entity.setOfficialFixedDays(30);
            entity.setOfficialFixedActiveTime(LocalDateTime.of(2026, 10, 1, 0, 0));
            entity.setOfficialFixedOverdueTime(LocalDateTime.of(2027, 10, 1, 0, 0));
            entity.setOfficialServiceStartTime(LocalDateTime.of(2026, 9, 30, 0, 0));
            entity.setOfficialAuthoMode(2);
            entity.setOfficialDeviceBrand("Lenovo");
            entity.setOfficialBatchOfflineCode(Boolean.TRUE);
            activationCodeRepository.save(entity);

            mockMvc.perform(get("/api/v1/admin/codes").param("keyword", REMARK).with(root))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.codes.items[0].official.status").value("USED"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.useStatusText").value("已使用"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.useStatus").value(1))
                    .andExpect(jsonPath("$.data.codes.items[0].official.useTime").value("2026-11-01T08:30:00"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.product").value("统信桌面操作系统 V20 专业版 全架构"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.device").value("联想 / ThinkPad X1"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.officialCode").value(0))
                    .andExpect(jsonPath("$.data.codes.items[0].official.checkedAt").value("2026-11-08T10:00:00"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.authoLimit").value(2))
                    .andExpect(jsonPath("$.data.codes.items[0].official.authoStatus").value(2))
                    .andExpect(jsonPath("$.data.codes.items[0].official.fixedYears").value(1))
                    .andExpect(jsonPath("$.data.codes.items[0].official.fixedMonths").value(0))
                    .andExpect(jsonPath("$.data.codes.items[0].official.fixedDays").value(30))
                    .andExpect(jsonPath("$.data.codes.items[0].official.fixedActiveTime").value("2026-10-01T00:00:00"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.fixedOverdueTime").value("2027-10-01T00:00:00"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.serviceStartTime").value("2026-09-30T00:00:00"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.authoMode").value(2))
                    .andExpect(jsonPath("$.data.codes.items[0].official.deviceBrand").value("Lenovo"))
                    .andExpect(jsonPath("$.data.codes.items[0].official.isBatchOfflineActiveCode").value(true));
        } finally {
            activationCodeService.deleteCode(id);
        }
    }

    /**
     * 未知 id 的单码验证返回 404，不泄露内部异常。
     */
    @Test
    void singleOfficialCheckReturns404ForMissingId() throws Exception {
        var root = SecurityMockMvcRequestPostProcessors.user("contract-root").roles("SUPER_ADMIN");
        mockMvc.perform(post("/api/v1/admin/codes/{id}/official-check", 99999998L).with(root))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 非管理员不能调用官方验证接口。
     */
    @Test
    void officialCheckEndpointsRejectPlainUser() throws Exception {
        var user = SecurityMockMvcRequestPostProcessors.user("contract-user").roles("USER");
        mockMvc.perform(post("/api/v1/admin/codes/{id}/official-check", 1L).with(user))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/admin/codes/official-check").with(user))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/codes/official-check/running").with(user))
                .andExpect(status().isForbidden());
    }
}
