package xyz.lukix.keygo.dto;

import org.junit.jupiter.api.Test;
import xyz.lukix.keygo.common.OfficialCheckStatus;
import xyz.lukix.keygo.entity.ActivationCode;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 官方验证状态文案推导：状态取值优先级与字段透传，纯逻辑无外部依赖。
 */
class OfficialStatusResponseTest {

    private static final LocalDateTime CHECKED_AT = LocalDateTime.of(2026, 11, 8, 10, 0);

    /** 构造一条带官方字段的激活码 */
    private static ActivationCode code(Integer useStatus, Integer officialCode, LocalDateTime checkedAt) {
        ActivationCode entity = new ActivationCode();
        entity.setCode("9AAAU9AAY3PKNUX5DMHLZQ8XR");
        entity.setOfficialUseStatus(useStatus);
        entity.setOfficialCode(officialCode);
        entity.setOfficialCheckedAt(checkedAt);
        return entity;
    }

    @Test
    void neverCheckedShowsUnverified() {
        // 即便残留了历史字段值，只要从未验证成功就一律显示"未验证"
        OfficialStatusResponse view = OfficialStatusResponse.from(code(1, 0, null));
        assertEquals("未验证", view.useStatusText());
        assertEquals(OfficialCheckStatus.NEVER_CHECKED, view.status());
        assertNull(view.checkedAt());
    }

    @Test
    void nonZeroOfficialCodeShowsInvalidCode() {
        // 存量数据（未写 official_status）按旧字段语义兜底
        OfficialStatusResponse view = OfficialStatusResponse.from(code(null, 40404, CHECKED_AT));
        assertEquals("无效码", view.useStatusText());
        assertEquals(OfficialCheckStatus.INVALID, view.status());
    }

    @Test
    void zeroCodeButMissingUseStatusShowsQueryError() {
        // 存量数据：旧的"查询异常"落库形态（officialCode=0 且 useStatus 为空）
        OfficialStatusResponse view = OfficialStatusResponse.from(code(null, 0, CHECKED_AT));
        assertEquals("查询异常", view.useStatusText());
        assertEquals(OfficialCheckStatus.ERROR, view.status());
    }

    @Test
    void useStatusOneMeansUsed() {
        OfficialStatusResponse view = OfficialStatusResponse.from(code(1, 0, CHECKED_AT));
        assertEquals("已使用", view.useStatusText());
        assertEquals(OfficialCheckStatus.USED, view.status());
    }

    @Test
    void otherUseStatusMeansUnused() {
        OfficialStatusResponse zero = OfficialStatusResponse.from(code(0, 0, CHECKED_AT));
        assertEquals("未使用", zero.useStatusText());
        assertEquals(OfficialCheckStatus.UNUSED, zero.status());

        OfficialStatusResponse two = OfficialStatusResponse.from(code(2, 0, CHECKED_AT));
        assertEquals("未使用", two.useStatusText());
        assertEquals(OfficialCheckStatus.UNUSED, two.status());
    }

    @Test
    void persistedInvalidWithZeroCodeShowsInvalidInsteadOfQueryError() {
        // 新协议：200 + row=null 的无效码落库形态（officialCode=0、useStatus 为空、status=INVALID）
        ActivationCode entity = code(null, 0, CHECKED_AT);
        entity.setOfficialStatus(OfficialCheckStatus.INVALID);
        OfficialStatusResponse view = OfficialStatusResponse.from(entity);
        assertEquals("无效码", view.useStatusText());
        assertEquals(OfficialCheckStatus.INVALID, view.status());
        assertEquals(0, view.officialCode());
    }

    @Test
    void persistedNonUosCodeShowsFormatHint() {
        // 非 UOS 码格式：未发起请求（officialCode 为空），status=NON_UOS
        ActivationCode entity = code(null, null, CHECKED_AT);
        entity.setOfficialStatus(OfficialCheckStatus.NON_UOS);
        OfficialStatusResponse view = OfficialStatusResponse.from(entity);
        assertEquals("非 UOS 码格式", view.useStatusText());
        assertEquals(OfficialCheckStatus.NON_UOS, view.status());
        assertNull(view.officialCode());
    }

    @Test
    void persistedStatusTakesPriorityOverLegacyDerivation() {
        // 已持久化 official_status 时优先采用，不再按旧字段兜底
        ActivationCode entity = code(null, 0, CHECKED_AT);
        entity.setOfficialStatus(OfficialCheckStatus.UNUSED);
        OfficialStatusResponse view = OfficialStatusResponse.from(entity);
        assertEquals("未使用", view.useStatusText());
        assertEquals(OfficialCheckStatus.UNUSED, view.status());
    }

    @Test
    void neverCheckedWinsOverStoredStatus() {
        // checkedAt 为空说明从未得到过官方结果，即使状态字段被外部写入也不展示为已验证
        ActivationCode entity = code(null, 0, null);
        entity.setOfficialStatus(OfficialCheckStatus.INVALID);
        OfficialStatusResponse view = OfficialStatusResponse.from(entity);
        assertEquals("未验证", view.useStatusText());
        assertEquals(OfficialCheckStatus.NEVER_CHECKED, view.status());
    }

    @Test
    void businessFieldsArePassedThrough() {
        LocalDateTime useTime = LocalDateTime.of(2026, 11, 1, 8, 30);
        ActivationCode entity = code(1, 0, CHECKED_AT);
        entity.setOfficialUseTime(useTime);
        entity.setOfficialProduct("统信桌面操作系统 V20 专业版 全架构");
        entity.setOfficialDevice("联想 / ThinkPad X1");

        OfficialStatusResponse view = OfficialStatusResponse.from(entity);
        assertEquals(1, view.useStatus());
        assertEquals(useTime, view.useTime());
        assertEquals("统信桌面操作系统 V20 专业版 全架构", view.product());
        assertEquals("联想 / ThinkPad X1", view.device());
        assertEquals(0, view.officialCode());
        assertEquals(CHECKED_AT, view.checkedAt());
    }

    @Test
    void newAuthorizationFieldsArePassedThrough() {
        LocalDateTime activeTime = LocalDateTime.of(2026, 10, 1, 0, 0);
        LocalDateTime overdueTime = LocalDateTime.of(2027, 10, 1, 0, 0);
        LocalDateTime serviceStart = LocalDateTime.of(2026, 9, 30, 0, 0);
        ActivationCode entity = code(1, 0, CHECKED_AT);
        entity.setOfficialStatus(OfficialCheckStatus.USED);
        entity.setOfficialAuthoLimit(2);
        entity.setOfficialAuthoStatus(2);
        entity.setOfficialFixedYears(1);
        entity.setOfficialFixedMonths(0);
        entity.setOfficialFixedDays(30);
        entity.setOfficialFixedActiveTime(activeTime);
        entity.setOfficialFixedOverdueTime(overdueTime);
        entity.setOfficialServiceStartTime(serviceStart);
        entity.setOfficialAuthoMode(2);
        entity.setOfficialDeviceBrand("Lenovo");
        entity.setOfficialBatchOfflineCode(Boolean.TRUE);

        OfficialStatusResponse view = OfficialStatusResponse.from(entity);
        assertEquals(2, view.authoLimit());
        assertEquals(2, view.authoStatus());
        assertEquals(1, view.fixedYears());
        assertEquals(0, view.fixedMonths());
        assertEquals(30, view.fixedDays());
        assertEquals(activeTime, view.fixedActiveTime());
        assertEquals(overdueTime, view.fixedOverdueTime());
        assertEquals(serviceStart, view.serviceStartTime());
        assertEquals(2, view.authoMode());
        assertEquals("Lenovo", view.deviceBrand());
        assertEquals(Boolean.TRUE, view.isBatchOfflineActiveCode());
    }
}
