package xyz.lukix.keygo.dto;

import xyz.lukix.keygo.common.OfficialCheckStatus;
import xyz.lukix.keygo.entity.ActivationCode;

import java.time.LocalDateTime;

/**
 * 官方（统信 UOS）联网验证状态，<b>仅管理端可见</b>。
 * <p>
 * 与本平台自身的 {@code status}（是否已申领/核销）相互独立：本字段反映该码在
 * 官方授权系统里的真实激活情况，两者不一致即提示可能存在线下激活、重复使用等异常。
 *
 * @param useStatus              官方 use_status 原值（1=已使用）；null 表示未取到有效状态
 * @param useStatusText          面向界面的展示文案（见 {@link OfficialCheckStatus#text()}）
 * @param useTime                官方记录的激活时间
 * @param product                官方产品名称
 * @param device                 官方记录的激活设备
 * @param officialCode           官方接口顶层业务 code（0=请求成功；非 0=码无效或官方侧异常；null=未发起请求）
 * @param checkedAt              最后一次官方验证结果发生变化（或首次验证）的时间；null 表示从未验证
 * @param status                 验证状态枚举（前端建议优先按此字段分支）
 * @param authoLimit             官方 autho_limit 原值（授权数量/期限类型，1/2/3）
 * @param authoStatus            官方 row.status 原值（授权子类型，如 2=固定时长；与 status 枚举无关）
 * @param fixedYears             官方 fixed_years（固定授权年限）
 * @param fixedMonths            官方 fixed_months（固定授权月数）
 * @param fixedDays              官方 fixed_days（固定授权天数）
 * @param fixedActiveTime        官方 fixed_active_time（固定授权生效时间）
 * @param fixedOverdueTime       官方 fixed_overdue_time（固定授权截止时间）
 * @param serviceStartTime       官方 service_start_time（售后服务开始时间）
 * @param authoMode              官方 autho_mode 原值（授权模式，1=Open、2=OEM 等）
 * @param deviceBrand            官方 device_brand（设备品牌）
 * @param isBatchOfflineActiveCode 官方 is_batch_offline_active_code（是否批量离线激活码）
 */
public record OfficialStatusResponse(
        Integer useStatus,
        String useStatusText,
        LocalDateTime useTime,
        String product,
        String device,
        Integer officialCode,
        LocalDateTime checkedAt,
        OfficialCheckStatus status,
        Integer authoLimit,
        Integer authoStatus,
        Integer fixedYears,
        Integer fixedMonths,
        Integer fixedDays,
        LocalDateTime fixedActiveTime,
        LocalDateTime fixedOverdueTime,
        LocalDateTime serviceStartTime,
        Integer authoMode,
        String deviceBrand,
        Boolean isBatchOfflineActiveCode
) {

    /** 官方接口查询成功的顶层码 */
    private static final int OFFICIAL_OK_CODE = 0;
    /** 官方 use_status 表示已使用的取值 */
    private static final int OFFICIAL_USED_STATUS = 1;

    /**
     * 由激活码实体构建官方状态视图。
     * <p>
     * 从未验证过的码也返回非 null 对象（状态为 {@link OfficialCheckStatus#NEVER_CHECKED}，文案"未验证"），
     * 前端加列时无需判空即可直接渲染 {@code useStatusText}。
     */
    public static OfficialStatusResponse from(ActivationCode entity) {
        OfficialCheckStatus status = resolveStatus(entity);
        return new OfficialStatusResponse(
                entity.getOfficialUseStatus(),
                status.text(),
                entity.getOfficialUseTime(),
                entity.getOfficialProduct(),
                entity.getOfficialDevice(),
                entity.getOfficialCode(),
                entity.getOfficialCheckedAt(),
                status,
                entity.getOfficialAuthoLimit(),
                entity.getOfficialAuthoStatus(),
                entity.getOfficialFixedYears(),
                entity.getOfficialFixedMonths(),
                entity.getOfficialFixedDays(),
                entity.getOfficialFixedActiveTime(),
                entity.getOfficialFixedOverdueTime(),
                entity.getOfficialServiceStartTime(),
                entity.getOfficialAuthoMode(),
                entity.getOfficialDeviceBrand(),
                entity.getOfficialBatchOfflineCode()
        );
    }

    /**
     * 状态推导：
     * <ol>
     *   <li>从未得到过官方结果（checkedAt 为空）→ 未验证；</li>
     *   <li>已持久化 official_status → 直接采用（覆盖 row=null 的无效码、非 UOS 码格式等）；</li>
     *   <li>存量数据（official_status 为空）按旧字段语义兜底：
     *       官方顶层 code 非 0 → 无效码；use_status 为空 → 查询异常；否则按 1=已使用 / 其他=未使用。</li>
     * </ol>
     */
    static OfficialCheckStatus resolveStatus(ActivationCode entity) {
        if (entity.getOfficialCheckedAt() == null) {
            return OfficialCheckStatus.NEVER_CHECKED;
        }
        OfficialCheckStatus stored = entity.getOfficialStatus();
        if (stored != null && stored != OfficialCheckStatus.NEVER_CHECKED) {
            return stored;
        }
        Integer officialCode = entity.getOfficialCode();
        if (officialCode != null && officialCode != OFFICIAL_OK_CODE) {
            return OfficialCheckStatus.INVALID;
        }
        Integer useStatus = entity.getOfficialUseStatus();
        if (useStatus == null) {
            return OfficialCheckStatus.ERROR;
        }
        return useStatus == OFFICIAL_USED_STATUS ? OfficialCheckStatus.USED : OfficialCheckStatus.UNUSED;
    }
}
