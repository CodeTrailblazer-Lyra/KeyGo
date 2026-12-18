package xyz.lukix.keygo.entity;

import jakarta.persistence.*;
import lombok.Data;
import org.hibernate.annotations.CreationTimestamp;
import xyz.lukix.keygo.common.AppConstants;
import xyz.lukix.keygo.common.OfficialCheckStatus;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "activation_code", indexes = {
        @Index(name = "idx_activation_code_used", columnList = "used"),
        @Index(name = "idx_activation_code_fetch_user", columnList = "fetch_user"),
        @Index(name = "idx_activation_code_fetch_time", columnList = "fetch_time")
})
public class ActivationCode {

    /** 备注字段最大长度（与列定义一致，服务层/控制层统一引用） */
    public static final int MAX_REMARK_LENGTH = 200;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 明文激活码（导入时原样存储，前端展示与核销均使用此值）
     */
    @Column(name = "code", nullable = false, unique = true, length = AppConstants.MAX_CODE_LENGTH)
    private String code;

    @Column(nullable = false)
    private Boolean used = false;

    /** 领取/核销时间（未使用时为 null） */
    private LocalDateTime fetchTime;

    /** 获取人用户名（未获取时为 null） */
    @Column(length = 50)
    private String fetchUser;

    /** 核销绑定的设备标识（未核销时为 null） */
    @Column(length = 100)
    private String deviceId;

    /** 过期时间（null=永不过期） */
    private LocalDateTime expireTime;

    /** 备注（来源/批次/用途） */
    @Column(length = MAX_REMARK_LENGTH)
    private String remark;

    // ==================== 官方联网验证结果（统信 UOS legalquery） ====================

    /** 官方验证状态枚举名；null 表示未验证或存量数据（存量数据按旧字段语义推导状态） */
    @Enumerated(EnumType.STRING)
    @Column(name = "official_status", length = 20)
    private OfficialCheckStatus officialStatus;

    /** 官方接口返回的 use_status（1=已使用）；null 表示未取到有效状态 */
    @Column(name = "official_use_status")
    private Integer officialUseStatus;

    /** 官方记录的激活/使用时间（由响应 use_time 的 epoch 秒转换） */
    @Column(name = "official_use_time")
    private LocalDateTime officialUseTime;

    /** 官方产品名称（响应 name_cn），可用于核对码与产品类型是否匹配 */
    @Column(name = "official_product", length = 100)
    private String officialProduct;

    /** 官方记录的激活设备（响应 manu_name + manu_device_name 拼接） */
    @Column(name = "official_device", length = 200)
    private String officialDevice;

    /**
     * 官方接口顶层业务 code（0=请求成功；非 0=码无效或官方侧异常；null=未发起请求）。
     * 是否存在/是否已使用等语义以 {@link #officialStatus} 为准
     */
    @Column(name = "official_code")
    private Integer officialCode;

    /** 本地最后一次官方验证结果发生变化（或首次验证）的时间 */
    @Column(name = "official_checked_at")
    private LocalDateTime officialCheckedAt;

    /** 官方 row.autho_limit 原值（授权数量/期限类型，1/2/3） */
    @Column(name = "official_autho_limit")
    private Integer officialAuthoLimit;

    /** 官方 row.status 原值（授权子类型，如 2=固定时长；与官方验证状态枚举无关） */
    @Column(name = "official_autho_status")
    private Integer officialAuthoStatus;

    /** 官方 row.fixed_years（固定授权年限） */
    @Column(name = "official_fixed_years")
    private Integer officialFixedYears;

    /** 官方 row.fixed_months（固定授权月数） */
    @Column(name = "official_fixed_months")
    private Integer officialFixedMonths;

    /** 官方 row.fixed_days（固定授权天数） */
    @Column(name = "official_fixed_days")
    private Integer officialFixedDays;

    /** 官方 row.fixed_active_time（固定授权生效时间，epoch 秒转本地时间） */
    @Column(name = "official_fixed_active_time")
    private LocalDateTime officialFixedActiveTime;

    /** 官方 row.fixed_overdue_time（固定授权截止时间，epoch 秒转本地时间） */
    @Column(name = "official_fixed_overdue_time")
    private LocalDateTime officialFixedOverdueTime;

    /** 官方 row.service_start_time（售后服务开始时间，epoch 秒转本地时间） */
    @Column(name = "official_service_start_time")
    private LocalDateTime officialServiceStartTime;

    /** 官方 row.autho_mode 原值（授权模式，1=Open、2=OEM 等） */
    @Column(name = "official_autho_mode")
    private Integer officialAuthoMode;

    /** 官方 row.device_brand（设备品牌） */
    @Column(name = "official_device_brand", length = 100)
    private String officialDeviceBrand;

    /** 官方 row.is_batch_offline_active_code（是否批量离线激活码） */
    @Column(name = "official_batch_offline_code")
    private Boolean officialBatchOfflineCode;

    @CreationTimestamp
    private LocalDateTime createTime;
}
