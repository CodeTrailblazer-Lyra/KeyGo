# KeyGo

激活码分发管理系统后端服务，基于 Spring Boot 4 + Java 25 构建，提供激活码申领 / 核销 / 管理、用户审核、公告、使用单位管理及统信 UOS 官方激活码联网验证等能力，与前端项目 [Keygo_Web_React](https://github.com/CodeTrailblazer-Lyra/Keygo_Web_React) 配套使用。

## 功能特性

- **用户与认证**
  - 表单登录 / 登出，Cookie 会话 + Remember-Me 持久化令牌（14 天）
  - 注册需管理员审核，密码 BCrypt 加密存储
  - 三级角色：`ROLE_SUPER_ADMIN` / `ROLE_ADMIN` / `ROLE_USER`
- **激活码申领**（登录用户）
  - 单个申领、批量申领（1-100 个），共享用户维度限流（5 次/分钟）
  - 可选使用单位写入该码备注
  - 我的申领记录分页查询
- **设备核销**（面向外部软件，无需登录态）
  - `POST /api/v1/codes/redeem`，IP 维度限流（15 次/分钟）
  - 失败话术统一，防止被用作激活码有效性探测；真实结果异步写入核销审计日志
- **激活码管理**（管理员）
  - 分页查询、状态筛选、备注关键词搜索
  - 标记已使用 / 恢复未使用（恢复仅超级管理员）、备注编辑、批量操作、删除（仅超级管理员）
  - Excel 批量导入（单次最多 5000 行）、按筛选条件导出
- **官方激活码联网验证**（统信 UOS 授权开放接口）
  - 按官方协议（会话引导 + POST JSON）调用 `legalquery` 接口，会话 Cookie 自动缓存与失效重建
  - 启动时异步执行全量验证；支持单个码实时验证与全量异步验证（批次互斥运行）
  - 回写官方使用状态、激活时间、产品、设备、授权详情等字段
  - 官方显示已激活但本地仍为未使用时，自动同步本地状态为已使用
  - 非 UOS 格式码就地标记不发起请求；官方不可达等异常保留上一次结果，不影响主流程
- **公告与使用单位**
  - 公告列表、发布（支持置顶 / 显示控制）、显示隐藏切换、删除
  - 使用单位列表、手动添加、文件批量导入（`.txt` / `.csv` / `.xlsx`）、删除
- **审计与可靠性**
  - 操作日志记录关键业务操作；核销审计日志专用线程池异步落库（有界队列，不丢记录）
  - Redis 旁路缓存统计 / 公告列表 / 单位列表，Redis 异常时自动进入冷却并回源 PostgreSQL
  - 内存固定窗口限流器（申领、核销、注册），带惰性清理 + 定时清扫防止内存膨胀

## 技术栈

- [Java 25](https://openjdk.org/) — 语言与运行时（Gradle Toolchain）
- [Spring Boot 4.1.1](https://spring.io/projects/spring-boot) — Web MVC、Security、Data JPA、Validation、Actuator
- [Spring Data Redis](https://spring.io/projects/spring-data-redis) — 只读热点数据旁路缓存
- [PostgreSQL](https://www.postgresql.org/) — 主数据库（测试环境使用 H2 PostgreSQL 兼容模式）
- [Apache POI 5.5.1](https://poi.apache.org/) — Excel 导入导出（SXSSF 流式写出）
- [Lombok](https://projectlombok.org/) — 样板代码简化
- [Gradle 9.9.4](https://gradle.org/) — 构建工具（Wrapper）
- JUnit 5 + MockMvc — 集成与契约测试

## 项目结构

```
src/
├── main/
│   ├── java/xyz/lukix/keygo/
│   │   ├── KeyGoApplication.java      # 应用入口
│   │   ├── common/                    # 通用响应 ApiResponse、业务常量、官方验证状态枚举
│   │   ├── config/                    # 安全配置、CORS、异步线程池、全局异常、Schema 迁移、启动验证
│   │   ├── controller/                # REST 控制器（认证、激活码、管理端、公告、单位）
│   │   ├── dto/                       # 请求 / 响应 DTO 与分页封装
│   │   ├── entity/                    # JPA 实体（用户、激活码、日志、公告、单位）
│   │   ├── repository/                # Spring Data JPA 仓库
│   │   └── service/                   # 业务服务（申领核销、官方验证、限流、缓存、日志等）
│   └── resources/
│       ├── application.yaml           # 公共配置（端口、数据源初始化、业务开关）
│       ├── application-dev.yaml       # 开发环境（本地 PostgreSQL / Redis）
│       ├── application-prod.yaml      # 生产环境（全部环境变量注入）
│       └── sql/                       # 幂等建表脚本（启动时自动执行）
└── test/                              # 集成测试、安全配置测试、限流 / 核销流程测试
```

## 快速开始

### 环境要求

- JDK 25
- PostgreSQL（开发默认 `localhost:5432`，库名 `keygo`）
- Redis（开发默认 `localhost:6379`，无密码）
- 无需本地安装 Gradle，使用仓库自带 Wrapper 即可

### 准备基础设施

```sh
# 创建开发数据库（与 application-dev.yaml 默认配置对应）
createdb -U postgres keygo

# 启动本地 Redis（示例：Docker）
docker run -d --name keygo-redis -p 6379:6379 redis:7
```

> 开发环境默认连接：PostgreSQL `localhost:5432/keygo`（`postgres` / `admin`），Redis `localhost:6379`。如与本机不一致，请修改 `src/main/resources/application-dev.yaml`。

### 启动应用

```sh
# 开发模式运行（默认 profile: dev，端口 18080）
./gradlew bootRun

# 或打包后运行
./gradlew bootJar
java -jar build/libs/KeyGo.jar

# 生产环境（需先注入环境变量，见下方配置说明）
java -jar build/libs/KeyGo.jar --spring.profiles.active=prod
```

启动时 `spring.sql.init` 会自动执行 `src/main/resources/sql/*.sql`（全部 `IF NOT EXISTS`，幂等可重复执行），并由 `SchemaMigration` 兜底补齐老库缺失列。首次部署会按 `sys_user.sql` 创建初始超级管理员 `wx`，**请登录后立即修改默认密码**。

### 运行测试

```sh
./gradlew test
```

测试使用 H2 内存库（PostgreSQL 兼容模式），Redis 缓存与官方联网验证均关闭，不依赖外部服务。

## 配置说明

### Profile

| Profile | 用途 | 数据源 / Redis | JPA |
|---------|------|----------------|-----|
| `dev`（默认） | 本地开发 | 本地默认连接，SQL 日志全开 | `ddl-auto: update` |
| `prod` | 生产部署 | 全部由环境变量注入 | `ddl-auto: validate`（禁止自动 DDL） |

### 生产环境变量（`prod`）

必选：

| 变量 | 说明 |
|------|------|
| `DB_HOST` / `DB_PORT` / `DB_NAME` | PostgreSQL 连接信息 |
| `DB_USERNAME` / `DB_PASSWORD` | PostgreSQL 账号密码 |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | Redis 连接信息 |
| `KEYGO_REMEMBER_ME_KEY` | Remember-Me Cookie 签名密钥（建议 ≥32 字符随机串） |

可选（带默认值）：

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `KEYGO_CORS_ALLOWED_ORIGINS` | `http://localhost:5173` | CORS 允许来源（逗号分隔，前端开发地址） |
| `HIKARI_MAX_POOL_SIZE` / `HIKARI_MIN_IDLE` | `20` / `10` | 连接池配置 |
| `LOG_FILE` | `/var/log/keygo/app.log` | 日志文件路径 |
| `LOG_MAX_SIZE` / `LOG_MAX_HISTORY` / `LOG_TOTAL_SIZE_CAP` | `100MB` / `30` / `10GB` | 日志滚动策略 |
| `KEYGO_LICENSE_CHECK_ENABLED` | `true`（prod） | 启动时官方激活码自动验证开关 |
| `KEYGO_LICENSE_INTERVAL_MS` | `300` | 相邻官方查询请求间隔毫秒 |
| `KEYGO_TRUSTED_PROXY_COUNT` | `0` | 可信反向代理层数；`0` 忽略 `X-Forwarded-For`，仅在应用只能经可信代理访问时设为层数 N |

### 业务配置项（`keygo.*`）

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `keygo.cache.enabled` | `true` | Redis 缓存总开关 |
| `keygo.security.trusted-proxy-count` | `0` | 可信代理层数（影响限流取客户端 IP 的方式） |
| `keygo.license.enabled` | `false`（prod 为 `true`） | 启动时自动全量同步开关（`false` 仅跳过启动同步，手动验证接口仍可用） |
| `keygo.license.url` | `https://license.chinauos.com/v1/openapi/legalquery` | 官方授权查询接口 |
| `keygo.license.session-url` | 空（按同源规则派生） | 官方会话接口地址 |
| `keygo.license.interval-ms` | `300` | 批量验证相邻请求间隔（防官方限流） |
| `keygo.license.timeout-seconds` | `10` | 单次请求连接 / 读取超时 |

## API 概览

统一响应格式 `{ code, message, data }`，`code === 0` 表示成功。认证方式为 Cookie 会话（Spring Security 表单登录 + Remember-Me）。

### 认证与用户

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| POST | `/api/v1/auth/login` | 公开 | 表单登录（`username` / `password`，支持 `remember-me`） |
| POST | `/api/v1/auth/logout` | 登录 | 登出 |
| POST | `/api/v1/auth/register` | 公开 | 注册（IP 限流 10 次/小时，需管理员审核后生效） |
| GET | `/api/v1/admin/users/me` | 登录 | 当前用户信息 |
| PATCH | `/api/v1/admin/users/password` | 登录 | 修改密码（改他人密码需管理员及以上） |
| GET | `/api/v1/admin/users` | 管理员 | 用户列表（仅返回同级及以下角色） |
| GET | `/api/v1/admin/users/pending` | 管理员 | 待审核用户列表 |
| PATCH | `/api/v1/admin/users/{id}/approve` | 管理员 | 审核通过 |
| PATCH | `/api/v1/admin/users/{id}/reject` | 管理员 | 审核拒绝 |
| PATCH | `/api/v1/admin/users/{id}/role` | 超级管理员 | 角色变更 |
| DELETE | `/api/v1/admin/users/{id}` | 超级管理员 | 删除用户 |

### 激活码申领与核销

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| GET | `/api/v1/codes/stats` | 登录 | 激活码统计（总数 / 可用 / 已使用） |
| POST | `/api/v1/codes/claim` | 登录 | 单个申领（用户限流 5 次/分钟，可传 `unit` 写入备注） |
| POST | `/api/v1/codes/batch-claim` | 登录 | 批量申领（1-100 个，与单个申领共享限流配额） |
| GET | `/api/v1/codes/my-codes` | 登录 | 我的申领记录（分页） |
| POST | `/api/v1/codes/redeem` | 公开 | 设备核销（IP 限流 15 次/分钟，统一失败话术） |

### 激活码管理（管理员）

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/admin/codes` | 列表（分页 + `status` / `keyword` 筛选，返回分页数据与统计） |
| PATCH | `/api/v1/admin/codes/{id}/use` | 标记已使用 |
| PATCH | `/api/v1/admin/codes/{id}/unuse` | 标记未使用（仅超级管理员，清除领取人与设备绑定） |
| PATCH | `/api/v1/admin/codes/{id}/remark` | 更新备注 |
| POST | `/api/v1/admin/codes/import` | Excel 批量导入（第一列激活码，第二列是否使用，第三列使用人，第四列使用单位） |
| POST | `/api/v1/admin/codes/export` | 按 `{status, keyword}` 导出 Excel |
| PATCH | `/api/v1/admin/codes/batch/use` | 批量标记已使用 |
| PATCH | `/api/v1/admin/codes/batch/unuse` | 批量标记未使用（仅超级管理员） |
| POST | `/api/v1/admin/codes/batch-delete` | 批量删除（仅超级管理员） |
| DELETE | `/api/v1/admin/codes/{id}` | 删除（仅超级管理员） |
| GET | `/api/v1/admin/codes/logs` | 操作日志（分页） |
| GET | `/api/v1/admin/codes/redeem-logs` | 核销审计日志（分页，可按 `result` 筛选） |
| POST | `/api/v1/admin/codes/official-check` | 发起全量官方验证（异步；已有任务进行中返回 409） |
| POST | `/api/v1/admin/codes/{id}/official-check` | 单个激活码立即验证（同步；官方不可达返回 502） |
| GET | `/api/v1/admin/codes/official-check/running` | 查询官方验证批次是否进行中 |

### 公告与使用单位

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| GET | `/api/v1/announcements` | 登录 | 公告列表 |
| POST | `/api/v1/announcements` | 管理员 | 发布公告（`content` ≤500 字符，可选 `pinned` / `visible`） |
| PUT | `/api/v1/announcements/{id}` | 管理员 | 切换显示 / 隐藏 |
| DELETE | `/api/v1/announcements/{id}` | 管理员 | 删除公告 |
| GET | `/api/v1/units` | 登录 | 使用单位列表 |
| POST | `/api/v1/admin/units` | 管理员 | 添加使用单位 |
| POST | `/api/v1/admin/units/import` | 管理员 | 批量导入单位（`.txt` / `.csv` 每行一个，`.xlsx` 取第一列，单次 ≤5000 条） |
| DELETE | `/api/v1/admin/units/{id}` | 管理员 | 删除使用单位 |

### 其他

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| GET | `/actuator/health` | 公开 | 健康检查 |

## 权限模型

| 角色 | 等级 | 说明 |
|------|------|------|
| `ROLE_SUPER_ADMIN` | 最高 | 拥有管理员全部权限，额外可修改角色、删除用户 / 激活码、恢复未使用、批量删除；不能操作自己或同为超级管理员的账号 |
| `ROLE_ADMIN` | 中 | 管理激活码、审核用户、发布公告、维护使用单位，只能查看同级及以下角色用户 |
| `ROLE_USER` | 普通 | 申领 / 查看自己的激活码、查看统计 / 公告 / 单位 |

安全策略要点：

- 未显式声明的 `/api/**` 端点默认要求登录，防止新增接口漏配保护规则
- 认证失败统一返回 401 JSON；权限不足返回 403
- 注册、申领、核销均有维度限流（单实例内存限流，多实例部署需替换为分布式方案）

## 官方激活码联网验证

本系统的 `used` 字段只反映"是否在本平台申领 / 核销"，官方验证服务通过统信 UOS 授权开放接口查询每个码在官方侧的真实激活状态：

1. **建会话**：`POST /v1/openapi/session`（`X-Lic-Client: h5` + 同源 `Origin`），获取 `lic_sid` 会话 Cookie（缓存 1700s，失效自动重建并重试一次）
2. **查询**：`POST /v1/openapi/legalquery?_allow_anonymous=true`，Body `{"code":"<清洗后的码>"}`

验证结果回写字段并以 `officialStatus` 汇总：`NEVER_CHECKED`（未验证）、`USED`（官方已使用）、`UNUSED`（官方未使用）、`INVALID`（无效码）、`NON_UOS`（非 UOS 码格式，清洗后非 16/25 位字母数字，不发起请求）、`ERROR`（查询异常）。

- 启动时执行全量验证（`keygo.license.enabled=true` 时），异步进行不阻塞启动；`enabled=false` 仅跳过启动同步，管理端手动全量 / 单码验证仍可用
- 官方接口客户端基于 JDK `java.net.http.HttpClient`（`JdkClientHttpRequestFactory`），`Origin` / `X-Lic-Client` / `Cookie` 请求头真实发出，无需设置 `-Dsun.net.http.allowRestrictedHeaders` 等任何 JVM 启动参数；连接超时与读取超时取 `keygo.license.timeout-seconds`
- 批量任务单线程串行执行并按 `interval-ms` 休眠，避免官方限流；手动全量任务与启动任务互斥
- 检测到"官方已激活但本地未使用"时自动同步本地状态为已使用
- 任何网络 / 解析异常仅记日志并保留该码上一次结果

## 数据库表

| 表 | 说明 |
|----|------|
| `sys_user` | 系统用户（BCrypt 密码、角色、审核状态） |
| `activation_code` | 激活码（明文码、使用状态、领取人、设备绑定、备注、官方验证字段） |
| `activation_log` | 核销审计日志（异步写入） |
| `operation_log` | 操作日志（申领、标记、导入、审核等关键操作） |
| `announcement` | 系统公告（置顶、显示控制） |
| `unit` | 使用单位 |
| `persistent_logins` | Remember-Me 持久化登录令牌 |

建表脚本位于 `src/main/resources/sql/`，全部 `IF NOT EXISTS` 幂等；`SchemaMigration` 在 Hibernate 初始化前完成旧列重命名与新增列补建，兼容存量库升级。

## 前端对接

- 前端开发服务器（`http://localhost:5173`）将 `/api/v1/*` 代理至后端 `http://localhost:18080`
- 生产环境推荐同源部署（前端静态资源由 Nginx 托管并反向代理 `/api/v1`），或配置 `KEYGO_CORS_ALLOWED_ORIGINS` 允许跨域
- 开发环境 CORS 默认放行 `http://localhost:5173`

## 构建与发布

推送至 `master` / `main` 分支时，GitHub Actions（`.github/workflows/gradle-publish.yml`）自动执行：

1. 安装 JDK 25 并执行 `gradle bootJar`
2. 生成版本号 `build-<时间戳>-<短SHA>`
3. 创建 GitHub Release 并上传 `KeyGo.jar`

本地构建产物位于 `build/libs/KeyGo.jar`（`bootJar` 任务固定名称与版本）。
