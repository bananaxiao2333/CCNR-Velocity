# CCNR-Velocity

[![CI](https://github.com/bananaxiao2333/CCNR-Velocity/actions/workflows/ci.yml/badge.svg)](https://github.com/bananaxiao2333/CCNR-Velocity/actions/workflows/ci.yml)
[![license](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![java](https://img.shields.io/badge/build-JDK%2021-ED8B00?logo=openjdk&logoColor=white)](build.gradle.kts)
[![velocity](https://img.shields.io/badge/Velocity-4.3.x-1f6feb)](build.gradle.kts)

Velocity 代理侧的 **Casdoor 直连设备码登录 + UUID 投影** 插件。

**单个插件 jar 即可运行**：内置 LimboAPI 1.2.0 虚拟等待室，玩家进服前先在代理进程内的 limbo 里完成
CCNR Pass 浏览器授权，看到可点击的设备码提示，通过后无缝进入 lobby。
运行时需要 **Velocity 4.3.x（协议 777）+ Java 25+**；构建仍用 JDK 21。

```
玩家 ──► Velocity ──► 内置 LimboAPI 虚拟等待室 ──► CCNR Pass 浏览器授权（设备码）
                          │  可见的可点击提示 + ActionBar 轮询
                          │  /api/device-auth + 轮询 /api/login/oauth/access_token
                          │  /api/get-user 取用户属性（缓存 + 熔断）
                          │  判定通过 → 改写 UUID/皮肤 → 离开 limbo → 进入 lobby
                          └─ 平时全员可进；维护期且开管制才按 maintenance.values 过滤
```

## 行为

| 时机 | 动作 |
|---|---|
| 玩家登录代理 | LimboAPI 在登录阶段把玩家送进内置虚拟世界（旁观模式，无地形），不进入任何后端服 |
| 玩家进入虚拟世界 | 发聊天可点击设备码提示 + ActionBar，启动轮询；提示此时客户端已处于完整 play 态，能正常渲染 |
| 玩家在 Pass 授权通过 | 解析 device token 取身份，调 `/api/get-user` 取属性 |
| 放行判定 | 平时只查禁用/邮箱（所有认证玩家可进）；维护期且开管制时才按 `maintenance.values` 过滤 |
| UUID 改写 | 通过反射把玩家 GameProfile UUID 改成 Casdoor 用户 UUID（可关闭），原始身份留档进 profile |
| 验证通过 | 改写身份后 `LimboPlayer.disconnect()` 离开虚拟世界，继续正常代理登录流程进入 `try` 里的 lobby |
| 验证拒绝/过期 | 断开并给出原因 |
| 维护联动 | 通过 Maintenance API 读内存状态；连接期临时加白名单，防止它抢先踢人，判定权归本插件 |
| 没有 / 未联动 Maintenance | 一律按非维护处理，不拦截任何认证玩家 |
| Casdoor 故障 | 已缓存用户继续用；冷用户按 `fail-open`（默认 `false` = 拒绝） |

## 构建与门禁

- **构建**：JDK 17–25（推荐 21）与网络；Gradle 由 wrapper 固定为 9.8.2。
  JVM 26 与 Spotless 的 google-java-format 不兼容，请切到 JDK 21。
- **运行**：Java 25+ 的 Velocity 4.3.x。LimboAPI 1.2.0 以 Java 25 编译并硬性要求协议 777，
  Velocity 3.4 / 4.0 / 4.2（协议 774）或 4.4（协议 778+）不匹配，请勿混用。

```bash
./scripts/check.sh          # spotlessCheck + 编译 + 单测 + shadowJar
./gradlew build             # 等价入口；产物在 build/libs/
```

## 安装

1. 把 `build/libs/ccnr-control-velocity-0.3.0.jar` 放进 Velocity 的 `plugins/`。
2. **不要**再单独安装 LimboAPI 插件；本 jar 已内置 LimboAPI 1.2.0，重复安装会与内置实例冲突。
   从 0.2.0 升级时请一并删除 `plugins/limboapi-*.jar`。
3. 启动一次，生成 `plugins/ccnr-control/config.properties`（LimboAPI 配置在
   `plugins/ccnr-control/limboapi/config.yml`）。
4. 确认 `client-id` / `client-secret` 与 `pass.ccnr.top` 上的应用一致。
5. `velocity.toml` 里配置 `lobby`，并设 `try = ["lobby"]`（验证通过后离开 limbo 才进入 lobby）。

## 配置

| 键 | 默认 | 说明 |
|---|---|---|
| `casdoor-endpoint` | 必填 | Casdoor 根地址，如 `https://pass.ccnr.top` |
| `client-id` / `client-secret` | 必填 | Casdoor 应用凭据 |
| `organization` | `ccnr` | 用户所属组织（owner） |
| `access-attribute` | `groups` | 放行判定的属性名；平时不按此过滤，仅维护管制时用 |
| `access-values` | `ccnr/ccnr_dev` | 属性值命中之一即放行，逗号分隔，大小写敏感 |
| `require-email-verified` | `true` | 是否要求邮箱已验证（平时也检查） |
| `rewrite-uuid` | `true` | 是否把游戏内 UUID 改成 Casdoor UUID |
| `login.show-command` | `false` | 是否展示"命令登录"备用提示 |
| `maintenance.enabled` | `false` | 是否联动 Maintenance 插件（读内存状态 + 临时加白名单防抢先踢人） |
| `maintenance.control` | `true` | 维护期是否真的按属性过滤（false=维护中也全放行） |
| `maintenance.values` | 同 `access-values` | 维护期放行属性值 |
| `fail-open` | `false` | Casdoor 故障且无缓存时是否放行 |
| `timeout-millis` | `2000` | 普通查询超时，100–30000 |
| `authorize-timeout-millis` | `5000` | 发起登录/取 token 超时，500–30000 |
| `user-cache-ttl-seconds` | `60` | 用户资料缓存秒数，0–3600 |
| `lobby-server` | `lobby` | 验证通过后进入的游戏服名（`auth-server` 仅为兼容旧配置保留） |
| `message.*` | 内置中文 | 玩家可见文案，可整段翻译 |

### 属性放在哪里都能读到

`access-attribute` 的属性来源覆盖：

1. device token 的 JWT claims（标量字段）；
2. `/api/get-user` 的用户顶层字段（如给 `is_dev` 加了自定义字段）；
3. `properties` 映射里的键值；
4. `custom` / `custom2` … `custom10` / `tag` / `title`；
5. `groups` / `roles`（按元素匹配）。

因此换判定属性只需改 `access-attribute` 与 `access-values`，不必改代码。

### 关于 UUID 改写

Velocity 没有公开的 `setGameProfile` API，插件在运行时定位持有 `GameProfile` 的字段，
用公开的 `GameProfile.withId()` 替换。不同 Velocity 版本字段布局可能变化，改写失败时会告警
但不阻断登录（如需严格失败可后续加开关）。改写会影响按旧 UUID 索引的皮肤/存档/权限，
请确认后再开启。

## 文档

| 文档 | 内容 |
|---|---|
| [docs/00-总览](docs/00-总览.md) | 定位、边界、失败模式 |
| [docs/01-工程规范](docs/01-工程规范.md) | 代码、日志、测试、门禁规则 |
| [docs/02-协议与事件](docs/02-协议与事件.md) | Casdoor 端点与属性来源 |
| [docs/03-部署与运维](docs/03-部署与运维.md) | 安装、排障、日志 |
| [docs/adr](docs/adr/README.md) | 架构决策记录 |

## 许可

本插件代码为 MIT，见 [LICENSE](LICENSE)。

**内置的 LimboAPI 1.2.0 采用 AGPL-3.0**。打包后的插件 jar 同时包含本插件与 LimboAPI，
对外分发时需遵守 AGPL-3.0 的源码提供义务；LimboAPI 源码见
<https://github.com/Elytrium/LimboAPI>，内置 jar 原始文件见 `libs/limboapi-1.2.0.jar`。
