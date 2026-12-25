# Device Simulator Vben Web 前端与旧页清理实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `device-simulator/web/` 完整实现覆盖 PRD v1.0 全部 8 个一级模块与 DS2 `2.0.0-rc.3` 138 个操作的 Vben 风格前端，托管到 `ControlServer`/`ConsoleServer`/`SingleGbWeb` 并删除全部 7 个旧静态页面，完成单测、双视口 Playwright 功能回归、Maven 校验后提交 PR。

**Architecture:** 同仓单包 Vite + Vue 3 + TypeScript + Ant Design Vue 4 + Pinia + Vue Router 工程，内置无登录同源 `pageToken` 引导、声明式 138 操作契约客户端与离线 Mock 回放引擎；构建产物打包至 `/web/` 由 Java `WebAppAssets` 统一托管，Docker 多阶段与 CI 同步切换至新版前端。

**Tech Stack:** Vue 3.5, TypeScript 5.8, Vite 6, Ant Design Vue 4, Pinia 3, Vue Router 4, Tailwind CSS 3, Vitest, Playwright, Java 17, Maven 3.9

**Spec:** `docs/superpowers/specs/2026-12-24-ds2-vben-web-design.md`

## Global Constraints

- 无产品账号、登录页、角色或场景成员体系；`pageToken` 仅驻留内存，不落 `localStorage`/Cookie。
- 严格遵守 `DS2 2.0.0-rc.3` OpenAPI（138 ops）与 374 条冻结 Mock，禁止修改 `docs/contracts/product-v1/`。
- 落实 PRD 18 项页面决策、36 项功能决策与 `apple-design`（按压反馈、1:1 分栏拖动、reduced-motion/transparency/contrast、键盘焦点）。
- 证据诚实：本地预览不计点播，无接收端证据显示「接收端结果未确认」，绝不将源画面填入接收区。
- 保留 `/sim/v1/*`、`/sim/v2/*`、`/api/*`、`/manual/api/*` 后端契约与 204/204 Mock 基线零退化。

## Review Focus

- **请求体禁止显式 `null`**：Ant Design Vue 表单清空字段常产生 `null`，必须在 `api/client.ts` 发送前递归剥离并配单测证明。
- **跨场景冲突跳转与原位返回（AC-70）**：工作台跳转到运行中心端口定位后返回，不能切换 `currentSceneId` 或丢失工作台筛选与视图选择。
- **NVR 跨页选中与翻页失焦保护（页面决策 18 / AC-75, AC-76）**：翻页后原选中通道不在当前页时必须提示「请选择通道」并禁用通道操作，防止误控上一页通道。
- **重启代次冲突与草稿保留（AC-83, AC-84）**：遇到 `403 INSTANCE_MISMATCH` 或 `412 STALE_REVISION` 时保留用户输入草稿并展示差异，不得清空表单或静默覆盖。
- **ConsoleServer / SingleGbWeb 无构建产物时的纯 Java 单测稳定性**：当 `web/dist` 未预构建时，`ConsoleServer` 构造不得抛 `IOException`，确保纯 `mvn test` 稳定通过。

---

### Task 1: 前端工程脚手架、DS2 138 操作契约客户端与离线 Mock 引擎

**Files:**
- Create: `web/package.json`, `web/tsconfig.json`, `web/vite.config.ts`, `web/tailwind.config.js`, `web/postcss.config.js`, `web/index.html`, `web/vitest.config.ts`
- Create: `web/src/styles/tokens.css`, `web/src/styles/motion.css`, `web/src/styles/main.css`
- Create: `web/src/api/catalog.ts`, `web/src/api/types.ts`, `web/src/api/client.ts`, `web/src/api/ds2.ts`, `web/src/api/legacy-console.ts`, `web/src/api/mock-transport.ts`
- Create: `web/src/stores/instance.ts`, `web/src/stores/scene.ts`, `web/src/stores/workspace.ts`, `web/src/stores/lab.ts`, `web/src/stores/ui.ts`
- Test: `web/tests/unit/ds2-contract.spec.ts`

- [ ] **Step 1:** 初始化 `web/` 依赖配置、TypeScript/Vite/Tailwind 配置及 `apple-design` + Vben 5 样式系统。
- [ ] **Step 2:** 从 `docs/contracts/product-v1/openapi.json` 生成完整 138 操作表 `catalog.ts` 并编写 `client.ts`（含 `null` 递归剥离、`X-DS-Token`/`X-DS-Run`、幂等键、乐观锁、202 轮询与统一错误分类）及 `ds2.ts`。
- [ ] **Step 3:** 实现 `mock-transport.ts`（支持加载冻结 `mock.json` 进行离线有状态功能回放）与 5 个 Pinia Store。
- [ ] **Step 4:** 编写并运行 `web/tests/unit/ds2-contract.spec.ts`，验证 138/138 operationId 全覆盖、`null` 剥离、幂等键、`412`/`403` 处理与每场景视图偏好隔离。

### Task 2: Vben 布局壳、通用组件、工作台、场景管理、模板与系统设置

**Files:**
- Create: `web/src/layouts/AppLayout.vue`, `web/src/router/index.ts`, `web/src/App.vue`, `web/src/main.ts`
- Create: `web/src/components/PlanConfirmModal.vue`, `web/src/components/RevisionConflictModal.vue`, `web/src/components/PreviewPlayer.vue`, `web/src/components/TemplateManagerDrawer.vue`
- Create: `web/src/views/workbench/WorkbenchView.vue`
- Create: `web/src/views/scenes/ScenesView.vue`
- Create: `web/src/views/settings/SettingsView.vue`
- Test: `web/tests/unit/workbench-scenes.spec.ts`

- [ ] **Step 1:** 实现 Vben 5 布局壳（8 一级导航、毛玻璃顶栏常驻场景选择器、快速体验、实例代次状态、浅/深色切换、窄屏抽屉导航）。
- [ ] **Step 2:** 实现 `PlanConfirmModal`、`RevisionConflictModal`、`PreviewPlayer`、`TemplateManagerDrawer`。
- [ ] **Step 3:** 实现工作台（0/1/2-8/9+ 自适应布局、NVR 计 1 台、自动|卡片|列表分场景记忆、异常定位与跨场景端口跳转原位返回）。
- [ ] **Step 4:** 实现场景管理（内置模板、启停、自启动、导入、重新分配/保留原值两种复制策略，无场景导出入口）与系统设置（saved/active 待应用区分、实例级备份与覆盖恢复）。
- [ ] **Step 5:** 运行 `workbench-scenes.spec.ts` 验证自适应分界、场景偏好与跨场景跳转保留筛选。

### Task 3: 模拟设备（含 NVR 多画面与独立配置抽屉）与测试端（含关系图）

**Files:**
- Create: `web/src/components/DeviceCreateDrawer.vue`, `web/src/components/DeviceConfigDrawer.vue`, `web/src/components/PtzControlPanel.vue`
- Create: `web/src/views/devices/DevicesView.vue`
- Create: `web/src/views/peers/PeersView.vue`
- Test: `web/tests/unit/devices-nvr.spec.ts`

- [ ] **Step 1:** 实现模板快速创建抽屉（页面决策 02：内置枪机/云台球机/移动设备/NVR，默认自动开机与本地测试上级，支持手动端口冲突定位）。
- [ ] **Step 2:** 实现模拟设备操作台（左侧分组/设备/通道树、中部预览、右侧多上级与协议状态、快捷触发报警/断网/重启/轨迹、底部记录、独立右侧配置抽屉与就地设备/轨迹/故障模板管理）。
- [ ] **Step 3:** 实现 NVR 单画面/四分屏/九分屏分页、双击放大与还原、跨页高亮与翻页后通道失焦保护（页面决策 18）。
- [ ] **Step 4:** 实现测试端统一列表（全部/本地模拟/外部目标筛选、外部目标禁用启停与故障）与自动布局可缩放平移连接关系图、ONVIF 发现与配对入口。
- [ ] **Step 5:** 运行 `devices-nvr.spec.ts` 验证能力显隐、NVR 分页计算、翻页失焦锁定与配置草稿保留。

### Task 4: 协议实验室、测试中心（含原生 Compose 基线面板）与运行中心

**Files:**
- Create: `web/src/components/TimelinePanel.vue`
- Create: `web/src/views/lab/ProtocolLabView.vue`
- Create: `web/src/views/test-center/TestCenterView.vue`
- Create: `web/src/views/test-center/LegacyBaselinePanel.vue`
- Create: `web/src/views/runtime/RuntimeView.vue`
- Test: `web/tests/unit/lab-testcenter.spec.ts`

- [ ] **Step 1:** 实现 `TimelinePanel`（按操作聚合阶段摘要 → 原处展开双列精简时序 → 单条脱敏详情与放大、暂停跟随与返回实时、隐藏心跳、检索与导出）。
- [ ] **Step 2:** 实现协议实验室（多标签复用与关闭释放、快速配对/本地创建配对、1:1 Pointer Events 可拖分栏与窄屏切换、自由调试 + 9 大专项调试切换不中断会话、接收端证据诚实展示、主动录制、历史提取与人工步骤标注）。
- [ ] **Step 3:** 实现测试中心（批量生成/导入/导出、规则管理、专用压测默认临时生成+固定身份/切换新鲜身份与已有设备、三列清理账本与失败项重试、兼容性验证、实例级报告收藏/基准/对比/复测/导出，以及承接 `ConsoleServer` 的 `LegacyBaselinePanel`）。
- [ ] **Step 4:** 实现运行中心（启动自检、服务、资源指标、按地址端口反查并支持来自工作台的高亮定位与返回、全局会话流、日志脱敏检索）。
- [ ] **Step 5:** 运行 `lab-testcenter.spec.ts` 验证标签复用键、证据诚实规则、压测身份策略与时间线状态。

### Task 5: 后端统一托管、彻底删除 7 个旧静态页面、更新构建与 CI

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/web/WebAppAssets.java`
- Modify: `src/main/java/io/github/lunasaw/devicesimulator/web/ControlServer.java`, `ConsoleServer.java`, `src/main/java/io/github/lunasaw/devicesimulator/gb/SingleGbWeb.java`
- Delete: `src/main/resources/device.html`, `device.js`, `device.css`, `index.html`, `console.css`, `single-gb.html`, `single-gb.js`
- Modify: `pom.xml`, `.gitignore`, `Dockerfile`, `.github/workflows/build.yml`, `scripts/browser-e2e.mjs`, `scripts/browser-native-ui.mjs`, `src/test/java/io/github/lunasaw/devicesimulator/gb/SingleGbWebIT.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/web/WebAppAssetsTest.java`

- [ ] **Step 1:** 实现 `WebAppAssets.java` 并改造 `ControlServer`、`ConsoleServer`、`SingleGbWeb` 统一托管新版 Vben 构建产物，删除 7 个旧静态文件。
- [ ] **Step 2:** 更新 `pom.xml` 资源打包、`.gitignore`、`Dockerfile` 多阶段构建、`.github/workflows/build.yml`、`scripts/browser-e2e.mjs`、`scripts/browser-native-ui.mjs` 与 `SingleGbWebIT.java`。
- [ ] **Step 3:** 编写 `WebAppAssetsTest.java` 验证同源 `pageToken` 注入、SPA 路由回退、目录穿越拒绝、CSP 响应头与旧页面路径不再存在。

### Task 6: 全量验证、整枝自审、验收记录与发起 PR

**Files:**
- Create: `web/tests/e2e/ds2-vben.spec.ts`
- Create: `docs/acceptance/ds2-vben-web-acceptance.md`

- [ ] **Step 1:** 运行 `pnpm --dir web typecheck`、`pnpm --dir web test:unit`、`pnpm --dir web build`。
- [ ] **Step 2:** 运行 Playwright 桌面（`1440×900`）与窄屏（`390×844`）功能回放（覆盖离线 Mock 场景 + 真实 `ControlServer` `/sim/v2` 同源进程闭环 + `ConsoleServer` 基线页面验证）。
- [ ] **Step 3:** 运行 `mvn -B -Dmaven.compiler.release=17 verify`、`bash scripts/mock-contracts.sh -Dmaven.compiler.release=17`、`docs/contracts/product-v1` 契约校验（确认 55/55 SHA-256 未漂移）。
- [ ] **Step 4:** 补齐验收文档 `docs/acceptance/ds2-vben-web-acceptance.md`，推送 `feat/ds2-vben-web` 并通过 `gh pr create` 发起 PR。
