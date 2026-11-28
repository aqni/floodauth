# 项目立项草稿：Fabric Java Xbox 混合认证 Mod

## 1. 项目目标

开发一个 Fabric 服务端 Mod，使没有购买 Minecraft Java Edition 的玩家，可以使用 Microsoft 个人账号登录 Java 服务器。

认证采用 Microsoft OAuth + Xbox Live / XSTS，取得 Xbox 用户身份（XUID），并复用 Floodgate 的身份体系。

目标是让同一个 Xbox 账号通过以下两种方式进入服务器时，共享同一个 Minecraft 角色：

- Bedrock 客户端：Geyser + Floodgate。
- Java 客户端：本项目 Mod。

项目不引入 Velocity，不启动额外代理进程，不修改 Floodgate 源码。

## 2. 部署架构

单个 Fabric Server JVM：

- Fabric API
- Geyser-Fabric
- Floodgate-Fabric
- 本项目 Java Xbox Auth Mod

服务器保持 `online-mode=true`。

Java 正版玩家继续使用原版 Mojang Session Authentication；Java Xbox 玩家通过本 Mod 完成 Microsoft / Xbox 身份认证；Bedrock 玩家继续使用 Geyser / Floodgate。

## 3. 身份兼容要求

优先复用 Floodgate 的公开 API 和身份规则。

核心要求：

- 使用真实、经过验证的 Xbox XUID 作为身份依据。
- 使用 Floodgate 兼容的 XUID → UUID 映射。
- 使用一致的 Gamertag、用户名规范化及前缀规则。
- 兼容 Floodgate Global Linking。
- Java Xbox 和 Bedrock 同账号必须使用相同最终 UUID、用户名和玩家数据。
- 不伪造 Bedrock 设备类型、输入方式等信息。
- 不依赖 Floodgate 非公开内部 API，不使用反射或修改 Floodgate 内部状态。

如果 Floodgate 公开 API 不足以实现身份注册或账号关联，应明确报告缺失能力，不擅自绕过。

## 4. 认证流程

使用方案 B：一次 TCP 连接完成认证。

预期流程：

1. Java 客户端连接 Fabric Server。
2. Mod 在 Login 阶段识别非正版认证路径。
3. 使用临时 GameProfile 继续进入 Configuration 阶段。
4. 通过 Minecraft 原版 Dialog API 展示 Microsoft Device Code 登录信息。
5. 玩家使用浏览器完成 Microsoft OAuth。
6. 服务端异步完成 Xbox Live Authentication 和 XSTS Authentication。
7. 获取并验证 XUID、Gamertag。
8. 查询 Floodgate 身份映射及 Global Linking。
9. 在玩家正式进入世界之前，将连接关联到最终身份。
10. 使用最终 UUID、用户名创建玩家实体并加载正确的玩家数据。
11. 完成 Configuration，进入游戏。

全程保持原始 TCP 连接，不使用 Transfer、Cookie 或第二次连接。

## 5. 登录生命周期与协议要求

重点研究 Minecraft 26.3 的 Login、Configuration 生命周期：

- GameProfile 在哪个阶段确定并发送给客户端。
- Configuration 阶段 Dialog 的发送和交互方式。
- Dialog 的 `open_url` 是否足以支持 Device Code 流程。
- OAuth 异步等待期间如何保持连接。
- 如何在 Configuration 完成前确定最终玩家身份。
- 如何处理临时 Profile 与最终 Profile 不一致。
- 如何保证客户端收到的 UUID 与服务端玩家实体 UUID 一致。
- 如何正确处理玩家列表、重复登录、权限、玩家数据加载和断开连接。

重点研究原版服务端登录实现，不要只依赖高层 Fabric 事件推测其行为。

## 6. 安全要求

- 不信任客户端自报的 UUID、XUID 和 Gamertag。
- 只接受经过 Microsoft / Xbox / XSTS 验证的身份。
- 不保存微软密码。
- Refresh Token 加密持久化。
- OAuth Session 绑定当前连接。
- 处理认证超时、取消、断开连接和重复提交。
- 防止未认证连接占用或踢出已认证玩家。
- 对同一 XUID 的并发登录制定明确策略。
- 避免临时身份和正式身份混淆。

## 7. 技术实现约束

- 目标平台：Fabric 26.3。
- Java 服务端 Mod。
- 可以使用 Mixin 接管必要的原版登录逻辑。
- 优先使用 Fabric API 和 Minecraft 公共 API。
- 不修改 Floodgate、Geyser 源码。
- 不引入 Velocity。
- OAuth 网络请求和轮询不得阻塞 Netty EventLoop 或 Minecraft Tick。
- 控制 Mixin 数量及作用范围。

## 8. 请 Codex 优先分析的问题

请先进行源码级调研和可行性分析，不要立即编写完整实现。

### P0：一次连接认证的可行性

1. Minecraft 26.3 的 GameProfile 是否允许在 Login 阶段先使用临时身份？
2. Configuration 阶段能否完成 OAuth 后，在不重新连接的情况下切换最终 UUID？
3. 客户端和服务端分别在哪个时点确定玩家 UUID？
4. 是否存在不修改客户端的办法，让客户端接受最终身份？
5. 如果无法切换，是否存在原版协议允许的其他一次连接方案？

### P0：Floodgate 集成

1. Floodgate-Fabric 公开 API 提供哪些身份映射和账号关联能力？
2. 是否支持第三方认证入口注册 Floodgate 身份？
3. Global Linking 如何查询和解析？
4. 如何保证与 Geyser 登录完全一致？
5. 是否必须增加 Floodgate 官方 API 或协议扩展？

### P1：OAuth 与 Xbox Authentication

1. Microsoft Device Code 流程的实现方式。
2. Xbox Live Authentication 和 XSTS 的完整调用链。
3. 如何取得并验证 XUID、Gamertag。
4. 无 Java Edition / Bedrock Edition 购买资格的个人微软账号是否可以完成所需认证。
5. Refresh Token 的安全持久化和续期。

### P1：原版 Dialog

1. Minecraft 26.3 Dialog API 的实际能力。
2. 如何在 Fabric 服务端发送 Dialog。
3. 如何处理 Dialog 生命周期和玩家取消。
4. 是否需要使用自定义点击事件，还是 `open_url` 已足够。

## 9. 输出要求

请先提交一份技术分析报告，包含：

- 登录生命周期时序图。
- 关键 Minecraft 类和方法。
- 相关 Fabric API。
- Floodgate 公开 API 能力清单。
- OAuth / Xbox Authentication 调用链。
- 一次连接认证的可行性判断。
- 临时 Profile 切换的协议限制。
- 需要 Mixin 的位置及风险。
- 最小可行原型设计。
- 明确区分已验证事实、源码推断和待实验假设。

如果一次连接方案无法在原版客户端上实现，请明确说明具体协议障碍，不要为了满足目标而假设客户端会接受服务器修改后的 UUID。

在完成分析并确定技术路线前，不要生成完整项目代码。