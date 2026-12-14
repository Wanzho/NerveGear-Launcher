# NerveGear 启动器维护说明（给所有 Agent）

## 先看这里：主线已经搬走

这个仓库（`Wanzho/NerveGear-Launcher`）停在 2026-12-05 的 `de51608`。之后的开发和发布都在 **[SAO-Server/nervegear-launcher](https://github.com/SAO-Server/nervegear-launcher)**，那边的 `main` 已经包含这里的全部提交，并在 2026-12-09 发布了 0.9.0。

- 新功能、修复、发布都去 SAO-Server 那个仓库做，按它自己的 `AGENTS.md` 走（开发基线是它的 `dev`）。
- 这里不再接新功能。只有 James 明确要求时才在这里改，改法同下面的规矩。

## 这个仓库是什么

NerveGear启动器 / NerveGear Launcher，SAO OATH 整合包专用启动器，从 HMCL v3.17.0.361 分叉。SAO 相关代码在 `HMCL/src/main/java/org/jackhuang/hmcl/sao/`，设计和协议见 [SAO-PLAN.md](SAO-PLAN.md)、[SAO-UPDATES.md](SAO-UPDATES.md)、[SOCIAL-PROTOCOL.md](SOCIAL-PROTOCOL.md)、[docs/sao-backend.md](docs/sao-backend.md)、[docs/sao-launch-handoff.md](docs/sao-launch-handoff.md)，打包见 [packaging/README.md](packaging/README.md)。`docs/README.md` 是上游 HMCL 的说明。

## 分支和提交

- `main` 是默认分支。从 `main` 开短分支（`fix/…`、`feat/…`、`docs/…`），PR 合回 `main`。不直接推 `main`，不 force push，不删别人的分支。
- 一个 PR 只做一件事，写清改了什么、跑了哪些检查。

## 构建和检查

需要 JDK 17（带 JavaFX 更省事，CI 用 Liberica `jdk+fx`）。

```sh
./gradlew compileJava checkstyleMain --no-daemon      # 改完 Java 先跑这个，约 2 分钟
./gradlew checkstyle --no-daemon                      # 全部 checkstyle（规则在 config/checkstyle）
./gradlew test --no-daemon                            # 测试，需要图形环境；Linux 无屏幕时用 xvfb-run --auto-servernum
./gradlew build --no-daemon                           # 完整构建，产物在 HMCL/build/libs/NerveGear-Launcher-*.jar/.exe/.sh/.deb
```

CI（`.github/workflows/gradle.yml`）在 Ubuntu 上跑 `xvfb-run ./gradlew build`。带运行时的安装包只在 Apple Silicon Mac 上用 `packaging/build-all.sh` 打，规矩见 `packaging/README.md`（不打开 App、不挂载 DMG、不启动游戏、低于 10 GB 空闲就停、从不推送或发布）。

## 不能提交的东西

- 构建产物：`HMCL/build/`、打好的 `.exe` `.dmg` `.deb`、带运行时的包、整合包 zip。
- 密钥：Ed25519 发布私钥、`MICROSOFT_AUTH_ID`、`CURSEFORGE_API_KEY`、`HMCL_SIGNATURE_KEY`、账号、Token、启动票据。`gradle.properties` 已被忽略，本地配置放那里。日志和诊断里不能出现密码、Token、票据和请求正文。
- 新的第三方 Jar。仓库里已有的 `lib/JFoenix.jar`、`authlib-injector-1.2.8.jar` 是上游或运行必需的，不要再加。
- 测试只用 `<上级目录>/<仓库名>-test-fixtures`，不碰真实玩家目录和 `.sao-oath-launcher`。

## 许可

保留 GPLv3、HMCL 的版权声明（源码头和关于页）和附加条款，源码保持公开。产品名 NerveGear启动器，数据目录 `.sao-oath-launcher`，不要改回 HMCL 的名字和目录。

## Java 代码风格（沿用上游 HMCL）

写新代码或改旧代码时遵守以下要求，不作为审查旧代码的标准。

- 新增 Java 文件里声明的每个类都加 JetBrains Annotations `@NotNullByDefault`。
- 可能为 `null` 的类型、字段、参数、返回值、局部变量、泛型参数都显式标 `@Nullable`，不能靠默认。
- 不可变数组和集合标 `@Unmodifiable` 或 `@UnmodifiableView`；数组用类型注解写法，例如 `String @Unmodifiable []`。
- 每个类、字段、方法都写文档，用 `///` Markdown 风格注释，内容要准确，写清行为、约束和副作用。复杂逻辑里加简短注释说明不明显的地方。
