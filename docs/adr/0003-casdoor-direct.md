# ADR-0003 · 移除 gRPC 中转，改为 Casdoor 直连 + 属性放行 + UUID 投影

- 状态：接受
- 日期：2026-12-19
- 决策者：CCNR

## 背景

0002 的登录经 CCNR-Data 控制面（gRPC）间接完成：插件调 `BeginDeviceLogin`，服务端代为走
Casdoor 设备码、写身份投影、再做准入。链路长、依赖多，且放行规则写在服务端，改一次规则要
跨仓库。现在需要把规则收敛为"某个属性等于某值即放行"，并让插件在认证后把玩家 UUID 改成
Casdoor 的 UUID。

## 决策

1. 删除整个 gRPC / protobuf / CCNR-Data 依赖；插件只连 `pass.ccnr.top`。
2. 设备码登录由插件直接调用 `/api/device-auth` 与 `/api/login/oauth/access_token`。
3. 放行改为配置驱动：`access-attribute`（默认 `is_dev`）的值命中 `access-values`
   （默认 `23hWLhwJ9kTeQlHA`）即放行；属性来源覆盖 claims / 顶层字段 / properties /
   custom* / groups / roles，避免把字段位置写死。
4. 认证通过后用反射 + `GameProfile.withId()` 把玩家游戏内 UUID 改成 Casdoor UUID，
   可配置开关，失败告警但不阻断。
5. 维护期对所有人照常认证，认证后再按 `maintenance.values` 判定一次。

## 后果

- 好处：链路短、规则改配置即可、身份以 Casdoor UUID 为准。
- 代价：失去 CCNR-Data 的会话时长统计；UUID 改写依赖 Velocity 内部结构，升级需回归测试。
- 取代：[0001](0001-velocity-sidecar.md) 与 [0002](0002-device-code-login.md) 的
  gRPC 中转部分；设备码 + limbo 的交互形态保留。
