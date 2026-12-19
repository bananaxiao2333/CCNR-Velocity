# 架构决策记录（ADR）

记录"为什么这样选"，不记录"怎么改代码"。每份 ADR 一旦接受就不再改写；结论变化时新增一份并标注取代关系。

| 编号 | 标题 | 状态 |
|---|---|---|
| [0001](0001-velocity-sidecar.md) | Velocity 侧车：同步准入 + 有界遥测 | 被 0003 取代 |
| [0002](0002-device-code-login.md) | 登录改为 CCNR Pass 设备码 + limbo | 部分被 0003 取代（设备码形态保留） |
| [0003](0003-casdoor-direct.md) | 移除 gRPC 中转，改 Casdoor 直连 + 属性放行 + UUID 投影 | 接受 |
| [0004](0004-embedded-limboapi.md) | 内置 LimboAPI 作为入服前等待室 | 接受 |

模板见 [template.md](template.md)。
