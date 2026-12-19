# ADR-0004 · 内置 LimboAPI 作为入服前等待室

- 状态：接受
- 日期：2026-12-19
- 决策者：CCNR

## 背景

1.20.1 客户端在"Login Success 已收到、Join Game 未收到"的中间态不会渲染聊天/ActionBar/标题，
因此单纯在登录阶段挂起并发送设备码提示，玩家看不到。改用代理进程内的虚拟世界（play 态）才能
显示可点击提示，验证通过后再无缝进入 lobby。

LimboAPI 与 Velocity 的协议版本绑定极严：

| 组件 | 最大协议 | 结果 |
|---|---|---|
| Velocity 3.4 / 4.0 / 4.2 | 774 | 1.1.26 期望 767（注册包冲突）；1.2.0 期望 777（关闭代理） |
| Velocity 4.3.x | 777 | LimboAPI 1.2.0 正好匹配 |
| Velocity 4.4.x | 778+ | 1.2.0 虽可启动但实测 Gson 不兼容 |

另外，把 LimboAPI 作为独立插件分发，会把版本匹配、重复安装、独立配置等负担转给服主。

## 决策

- 插件发行版**内置 LimboAPI 1.2.0**：`libs/limboapi-1.2.0.jar` 只进入 shadowJar，
不与编译 classpath 混用；
- 运行时要求提升为 **Velocity 4.3.x（协议 777）+ Java 25+**；构建仍用 JDK 21；
- 由 `EmbeddedLimbo` 手工构造 LimboAPI、登记最小 PluginContainer、调用其初始化，
`PassLimbo` 直接使用内置的 `LimboFactory`；
- 插件元数据不再声明 `limboapi` 依赖，也不再要求服主安装独立 LimboAPI；
- 内置 LimboAPI 的更新检查失败只告警、不阻断启动；
- LimboAPI 采用 AGPL-3.0，发行文档需保留其源码地址与许可说明。

## 后果

- 好处：一个 jar 即可运行；没有独立 limbo 进程/端口；版本匹配由插件自己负责；玩家能看到提示。
- 代价：必须升级代理到 Velocity 4.3.x 与 Java 25；不能再使用独立 LimboAPI 做其它用途（会冲突）；
打包产物因 AGPL 需按 AGPL 履行源码提供义务。
- 重新评估时机：Velocity 升级到 4.4+（需换 LimboAPI 版本并重新验证 Gson）、或 LimboAPI
发布匹配新协议且可正常加载时。
