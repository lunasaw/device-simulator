# Device Simulator Vben Web 前端与旧页清理架构设计

**状态**：已确认（进入实施）  
**契约基线**：`DS2 2.0.0-rc.3`（`master` 提交 `f4e717a8e1d418842c5d59295e34186061cff49c`；`openapi.json` SHA-256 `18d5f7635fcad4dc33bfef1b77ddd3f96add1d4e613ae43cfd7d46c35e9b61db`，`mock.json` SHA-256 `4d5911f50277682dbc5bafce134045d72605e21c2f6002625c045dacb5718395`）  
**产品基线**：[PRD v1.0](../../product/device-simulator-prd.md)（36 项功能决策 · 18 项页面决策 · 87 个验收场景）  
**交互规范**：`apple-design` Skill + Vben 5 浅色/深色主题与管理布局体系

---

## 1. 意图、目标与非目标

### 1.1 目标
1. 在 `device-simulator/web/` 中完整构建 Device Simulator 独立 Vben 风格管理前端（Vue 3 + TypeScript + Vite + Ant Design Vue 4 + Pinia + Vue Router + Tailwind CSS），无登录、无角色权限、打开即用。
2. 完整实现 PRD v1.0 全部 8 个一级导航模块（工作台、模拟设备、测试端、协议实验室、测试中心、场景管理、运行中心、系统设置）、18 项页面决策、36 项功能决策与全部 **138 个 `/sim/v2` OpenAPI 操作**的声明式 API 适配。
3. 落实 `apple-design` 交互细节：按压即反馈（`pointer-down` 响应、移开取消、键盘激活单次提交）、受控抽屉/面板同路径进出与焦点回返、协议实验室 1:1 指针拖拽分栏、半透明毛玻璃顶栏、字号自适应字距与行高、完整支持 `prefers-reduced-motion` / `prefers-reduced-transparency` / `prefers-contrast` 与桌面/窄屏双视口。
4. 彻底删除旧版 7 个静态页面文件（`device.html`、`device.js`、`device.css`、`index.html`、`console.css`、`single-gb.html`、`single-gb.js`），由 `WebAppAssets` 统一托管新版 Vben 构建产物到 `ControlServer`、`ConsoleServer` 与 `SingleGbWeb`，保留既有 `/sim/v1/*`、`/api/*`、`/manual/api/*` HTTP JSON 契约，并同步迁移 `NativeRunsTest`、`SingleGbWebIT`、`scripts/browser-e2e.mjs`、`scripts/browser-native-ui.mjs`、`Dockerfile` 与 `.github/workflows/build.yml`。

### 1.2 非目标与约束
- **无账号/登录/权限体系**：不设 `/login`、JWT、用户/角色/场景成员接口；通过同源 `<meta name="ds-page-token">` 引导获取 `pageToken`（仅驻留内存，不落 `localStorage`/Cookie）并调用 `GET /sim/v2/instance` 获取 `runId`。
- **不修改冻结契约**：严禁修改 `docs/contracts/product-v1/` 下的 `openapi.json`、`mock.json` 或 `SHA256SUMS`。
- **证据诚实**：本地预览不计入协议点播；无接收端证据显示「接收端结果未确认」，首包超时显示「等待接收媒体 / 首包超时」；绝不将设备源画面冒充接收画面。
- **不把构建产物提交进 Git**：`web/dist/` 写入 `.gitignore`，`pom.xml` 通过 `<resource>` 自动将 `web/dist` 打包进 `/web/`，Dockerfile 采用多阶段构建（`node:22-slim` → `maven:3.9.11-eclipse-temurin-17` → `eclipse-temurin:17-jre`）。
- **默认验收口径**：Vitest 单元测试 + Playwright 桌面（`1440×900`）与窄屏（`390×844`）功能回放（覆盖离线冻结 Mock 与同源真实 `/sim/v2` 后端）+ Java 17 `mvn -B verify` + `scripts/mock-contracts.sh` 204/204 双轮回归。功能回放不做像素视觉验收。

---

## 2. 方案对比与选型

| 方案 | 优点 | 权衡 | 结论 |
| --- | --- | --- | --- |
| **A：同仓 `web/`（Vue 3 + Ant Design Vue 4 + Vben 5 架构/视觉体系精简实现）** | 单仓原子演进；无登录/多租户/几十个 Vben monorepo 内部包冗余；构建快、Docker/JAR 单产物部署简单 | 需在 `web/src/layouts/` 自行维护精简 Vben 5 布局壳与主题 Token | **已选定** |
| B：完整 Vben 5 monorepo 独立仓库 | 复用全部 `@vben/*` 内部包 | 体积重、跨仓发版与契约同步成本高、大量账号权限代码需反复裁剪 | 放弃 |

关于旧页面清理：选定 **全量删除全部 7 个旧静态资源**，由统一 `WebAppAssets` 托管新版 Vben SPA（支持 `v2` / `console` / `manual` 入口元信息注入），并在新版前端「测试中心 → 压测」内集成原生 Compose 基线压测视图以平滑承接 `ConsoleServer` 与 `scripts/browser-e2e.mjs` CI 验收。

---

## 3. 前端架构设计

### 3.1 目录结构（`web/`）
```text
web/
├── index.html                        # 含 PAGE_ACCESS / ENTRY_MODE 占位元标签
├── package.json                      # Vue 3, Vite 6, Ant Design Vue 4, Pinia, Vue Router, Vitest, Playwright
├── tsconfig.json
├── vite.config.ts                    # 开发代理 /sim/v2 & /api & /manual；生产输出 dist/
├── src/
│   ├── main.ts                       # 仅挂载应用、Pinia、Router、Antd、apple-design 样式与无感引导
│   ├── styles/
│   │   ├── tokens.css                # Vben 5 浅/深色 Token、光学字号字距、毛玻璃材质
│   │   └── motion.css                # apple-design 按压反馈、同路径抽屉、reduced-motion/transparency/contrast
│   ├── api/
│   │   ├── catalog.ts                # 由 openapi.json 生成的 138 操作元信息表（method/path/write/plan/confirm/stream）
│   │   ├── client.ts                 # X-DS-Token/X-DS-Run 注入、Idempotency-Key、If-Match、预览/确认、202 轮询、403/409/412 统一错误
│   │   ├── ds2.ts                    # 138 个强类型 DS2 API 方法封装（100% 覆盖 openapi.json）
│   │   ├── legacy-console.ts         # 仅在 console/manual 入口模式对接 /api/* & /manual/api/*
│   │   └── mock-transport.ts         # 离线回放适配器：消费冻结 mock.json + 有状态内存回放引擎
│   ├── stores/
│   │   ├── instance.ts               # pageToken(内存)、instanceId、runId、capabilities、entryMode、重启重连状态
│   │   ├── scene.ts                  # 场景列表、currentSceneId、每场景独立视图偏好（auto|card|list）
│   │   ├── workspace.ts              # 当前场景工作区、全局异常提示定位（含跨场景端口跳转与原位返回）
│   │   ├── lab.ts                    # 多标签 Lab 复用键、自由/专项模式、录制状态、时间线长轮询与暂停跟随
│   │   └── ui.ts                     # 主题（light/dark）、侧栏折叠、预览租期管理（离开自动释放独占预览）
│   ├── layouts/
│   │   └── AppLayout.vue             # Vben 5 布局壳：固定 8 一级导航 + 毛玻璃顶栏（常驻场景选择器、快速体验、实例状态、主题切换）+ 窄屏抽屉菜单
│   ├── components/
│   │   ├── PlanConfirmModal.vue      # 预览影响范围、版本/会话变更、二次确认输入（DELETE/RESET/RESTORE）
│   │   ├── RevisionConflictModal.vue # 412 STALE_REVISION 字段 diff 对比，保留草稿重读合并
│   │   ├── PreviewPlayer.vue         # 独占预览（LOCAL/RECEIVER/AUDIO），严格区分源画面与接收画面、支持租期续约与关闭释放
│   │   ├── DeviceCreateDrawer.vue    # 页面决策 02：右侧模板快速创建抽屉，默认云台球机一键创建
│   │   ├── DeviceConfigDrawer.vue    # 页面决策 03：右侧独立配置抽屉，支持 LATER/NOW、影响预览与回退显示
│   │   ├── TemplateManagerDrawer.vue # 页面决策 14：就地管理设备/轨迹/故障模板
│   │   ├── PtzControlPanel.vue       # 云台方向/速度/预置位/巡航/扫描（按能力显隐）
│   │   └── TimelinePanel.vue         # 页面决策 07：按操作折叠摘要 → 精简双列时序 → 单条脱敏详情 & 放大
│   ├── views/
│   │   ├── workbench/WorkbenchView.vue          # 1. 工作台（0/1/2-8/9+ 自适应、自动|卡片|列表、跨场景冲突跳转）
│   │   ├── devices/DevicesView.vue              # 2. 模拟设备（分组/设备/通道树、操作台、NVR 单/4/9 分屏翻页、配置与模板）
│   │   ├── peers/PeersView.vue                  # 3. 测试端（统一列表 + SVG 自动布局关系图缩放平移 + ONVIF 发现）
│   │   ├── lab/ProtocolLabView.vue              # 4. 协议实验室（多标签复用、快速配对、1:1 拖拽双栏、自由/9大专项、录制提取）
│   │   ├── test-center/TestCenterView.vue       # 5. 测试中心（专用压测临时/已有与固定/新鲜身份、兼容性验证、实例级报告与对比、原生基线面板）
│   │   ├── scenes/ScenesView.vue                # 6. 场景管理（内置模板、启停、自启动、导入、两种复制策略、无场景导出）
│   │   ├── runtime/RuntimeView.vue              # 7. 运行中心（启动自检、服务、端口反查与定位高亮、全局会话流、日志脱敏）
│   │   └── settings/SettingsView.vue            # 8. 系统设置（saved/active 待生效区分、端口/网络/协议/媒体/留存、实例备份与覆盖恢复）
│   └── router/index.ts               # 8 个一级路由 + 嵌套定位查询参数（如 /runtime?tab=ports&port=5061）
└── tests/
    ├── unit/                         # Vitest：API 138 覆盖率、请求头与幂等/并发处理、自适应视图边界、NVR 分页选中、时间线关联
    └── e2e/                          # Playwright：桌面(1440x900) & 窄屏(390x844) 离线 Mock 与同源真实 /sim/v2 闭环回放
```

### 3.2 关键交互与契约机制
1. **无感引导与重启恢复**：启动时读取 `<meta name="ds-page-token">` 与 `<meta name="ds-entry-mode">`，调用 `GET /sim/v2/instance` 初始化 `runId`；若后续请求返回 `403 INSTANCE_MISMATCH`，保留当前表单草稿，展示顶部横幅与「重新连接新实例」按钮，不静默重发写请求。
2. **严格 JSON 与幂等/乐观锁**：前端客户端自动剔除 `undefined`/`null` 字段，写操作自动生成 `Idempotency-Key`（同一次重试沿用原键，新操作换键），更新配置附带 `If-Match: "<revision>"`（`apply*` 同时传正文 `revision`），支持 `X-DS-Mode: PREVIEW` → `DS2Plan` 弹窗 → `X-DS-Mode: EXECUTE` + `X-DS-Plan` + `X-DS-Confirm` 两段式确认。
3. **18 项页面决策落地**：
   - 自适应首页（0 引导 / 1 单机 / 2–8 卡片 / 9+ 列表，NVR 计 1 台，每场景独立记忆 `auto|card|list`）；
   - NVR 单画面 / 四分屏 / 九分屏分页与双击放大还原，翻页后原通道不在当前页时提示「请选择通道」并锁定通道操作；
   - 取消场景导出入口、取消「资源中心」一级菜单、取消媒体素材库上传页（唯一内置动态素材）；
   - 实验室 1:1 Pointer Events 分隔条拖动、自由/专项切换不中断已有会话、接收区绝不复用设备源画面；
   - 测试中心压测默认「临时生成 + 固定身份」，分离三列清理账本（本地/对端/恢复）并支持仅重试失败项。

---

## 4. 后端托管与旧页清理设计

1. **新增 [`WebAppAssets.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/web/WebAppAssets.java)**：
   - 统一从 classpath `/web/`（开发回退 `web/dist/`）读取构建产物；
   - 严格路径规范化防止目录穿越，设置 `Cache-Control: no-store`（HTML）或 `immutable`（`/assets/*`）、`X-Content-Type-Options: nosniff`、`Content-Security-Policy`（允许 `blob:`/`data:` 用于预览与图表，禁用外网来源）；
   - 读取 `index.html` 时替换 `PAGE_ACCESS` 与 `ENTRY_MODE` 占位符，SPA 前端路由回退至 `index.html`。
2. **清理 7 个旧静态文件**：
   - 删除 `src/main/resources/{device.html,device.js,device.css,index.html,console.css,single-gb.html,single-gb.js}`。
3. **改造 3 个服务端入口**：
   - [`ControlServer`](../../../src/main/java/io/github/lunasaw/devicesimulator/web/ControlServer.java)：`web=true` 时通过 `WebAppAssets` 托管新版 Vben SPA（`entryMode="v2"`，`pageToken` 注入），完整保留 `/sim/v1/*` 与 `/sim/v2/*`。
   - [`ConsoleServer`](../../../src/main/java/io/github/lunasaw/devicesimulator/web/ConsoleServer.java)：移除对旧 `/index.html` 与 `/console.css` 的硬编码依赖，改由 `WebAppAssets` 托管新版 Vben SPA（`entryMode="console"`），完整保留 `/api/status`、`/api/init`、`/api/start`、`/api/stop`、`/api/destroy`、`/api/native/*`。
   - [`SingleGbWeb`](../../../src/main/java/io/github/lunasaw/devicesimulator/gb/SingleGbWeb.java)：移除对旧 `/single-gb.html`、`/single-gb.js`、`/console.css` 的硬编码依赖，`/` 改由 `WebAppAssets` 托管新版 Vben SPA（`entryMode="manual"`），完整保留 `/api/status`、`/api/preview.mp4` 及 POST 控制接口。
4. **同步构建、测试与 CI**：
   - [`pom.xml`](../../../pom.xml)：添加 `web/dist` → `web` 打包资源目录。
   - [`Dockerfile`](../../../Dockerfile)：前置 `node:22-slim` 构建阶段运行 `pnpm install --frozen-lockfile && pnpm build`，再将 `web/dist` 传入 Maven 构建阶段。
   - [`.github/workflows/build.yml`](../../../.github/workflows/build.yml)：增加 Node 22 + `pnpm` 构建、Vitest 单测与 Playwright 回归，并更新 [`scripts/browser-e2e.mjs`](../../../scripts/browser-e2e.mjs) / [`scripts/browser-native-ui.mjs`](../../../scripts/browser-native-ui.mjs) / [`SingleGbWebIT.java`](../../../src/test/java/io/github/lunasaw/devicesimulator/gb/SingleGbWebIT.java) 对接新版 Vben 页面。

---

## 5. 回退策略

所有新增前端源码位于 `web/`，托管适配集中在 `WebAppAssets` 及 3 个 Server 入口；如需回退，切回 `master` 提交 `f4e717a8e1d418842c5d59295e34186061cff49c` 即可完整恢复既有静态页与构建流程，不影响 `stateDir/v2/` 持久化配置与 `/sim/v2` 控制面契约。
