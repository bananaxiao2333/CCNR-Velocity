# AGENTS.md · 在本仓库工作的硬性约定

规范全文见 [docs/01-工程规范](docs/01-工程规范.md)。这里只列最容易踩的。

## 命令

```bash
./scripts/check.sh          # 提交前必须全绿
./gradlew test              # 快速迭代
```

需要 **JDK 17–25**（JRE 不行；推荐 21），Gradle 用仓库内 wrapper，不要另装。

## 提交前必须过

`scripts/check.sh`：spotlessCheck、`-Xlint:all -Werror` 编译、JUnit、shadowJar。
CI 跑同一份脚本。

## 禁止

| 禁止 | 说明 |
|---|---|
| 占位代码 / 假实现 | 不写空方法、不返回假数据、不留"以后再实现" |
| 未使用的字段 / 配置项 | 配置项必须有读取点与文档 |
| 阻塞游戏线程 | 所有 HTTP 调用必须带 deadline；禁无限等待、禁重试风暴 |
| 打印 token | token / device_code 绝不写进日志，只留内存 |
| 无界缓存 | 用户缓存必须有 TTL 上限 |

## 改动时

- **改放行规则**：`access-attribute` / `access-values` 是配置驱动，优先改配置而非写死字段；
  新增属性来源在 `CasdoorClient.parseUser` 收集，`AccessPolicy` 保持纯逻辑。
- **改配置**：`PluginConfig` 增加校验与范围、`config.properties` 增加注释、README 配置表同步。
- **日志**：登录通过/拒绝/故障用 INFO/WARN；**绝不打印 token**。
- **测试**：放行判定、配置解析、用户属性解析走真实逻辑，用纯数据构造，不连真实 Casdoor。

## 架构

本仓库是 **Casdoor 直连插件**：通过 OIDC device flow + REST `/api/get-user` 完成认证与
放行，按 `access-attribute` 属性判定，认证后把游戏内 UUID 改成 Casdoor UUID。
不依赖 gRPC、protobuf 或 CCNR-Data。维护期通过状态文件与第三方维护插件联动。
