# Device Simulator Vben Web 前端与旧页清理验收记录

本文记录 `device-simulator` 独立 Vben 前端实现（`web/`）、[`WebAppAssets`](../../src/main/java/io/github/lunasaw/devicesimulator/web/WebAppAssets.java) 统一托管与旧版 7 个静态页面清理的隔离 Mock 契约与双视口功能验收证据。

## 1. 契约与基线摘要

- **基础分支 / 回退基线**：`master` `f4e717a8e1d418842c5d59295e34186061cff49c`
- **DS2 契约版本**：`DS2 2.0.0-rc.3`（`docs/contracts/product-v1/SHA256SUMS` **55/55 OK**，零修改）
  - `openapi.json`: `18d5f7635fcad4dc33bfef1b77ddd3f96add1d4e613ae43cfd7d46c35e9b61db`（`138` ops 全量映射至 `web/src/api/catalog.ts` & `ds2.ts`）
  - `mock.json`: `4d5911f50277682dbc5bafce134045d72605e21c2f6002625c045dacb5718395`（`374` static mocks）
- **删除的旧版静态页面（7/7 彻底删除）**：
  - `src/main/resources/device.html`、`device.js`、`device.css`
  - `src/main/resources/index.html`、`console.css`
  - `src/main/resources/single-gb.html`、`single-gb.js`

## 2. 功能与交互覆盖清单

- **无账号/登录体系（功能决策 25）**：打开即用，无登录页/用户/角色/场景成员菜单；通过同源 `<meta name="ds-page-token">` 与 `<meta name="instance">` 仅在内存持有 `pageToken`，自动携带 `X-DS-Token` 与 `X-DS-Run`。
- **8 个一级导航模块**：工作台、模拟设备、测试端、协议实验室、测试中心、场景管理、运行中心、系统设置。
- **关键页面决策核验**：
  - 页面决策 01/15/17（工作台自适应 0/1/2-8/9+、每场景独立视图偏好、跨场景端口冲突跳转运行中心与原位返回保留筛选）；
  - 页面决策 02/03/14/18（模板快速创建抽屉、设备操作台与独立配置抽屉、就地设备/轨迹/故障模板管理、NVR 单/4/9 分屏分页与翻页失焦锁定）；
  - 页面决策 04（测试端统一列表与外部目标禁启停限制、只读缩放平移连接关系图）；
  - 页面决策 05/06/07/08（多标签复用、1:1 Pointer Events 拖拽双栏、自由/9 大专项切换不中断会话、接收端证据诚实展示、按操作折叠时序与只读历史提取）；
  - 页面决策 09/10（专用压测默认临时生成 + 固定身份、三列清理账本、实例级报告与 `LegacyBaselinePanel` 承接 Compose 基线）；
  - 页面决策 11/12（取消场景导出入口、保留重新分配与保留原值两种副本复制策略）。

## 3. 实跑验收结果（全部 Failures=0, Errors=0, Skipped=0）

| 门禁项 | 命令 | 结果 |
| --- | --- | --- |
| 前端单测（138 操作对齐 + PRD 不变量） | `pnpm --dir web test:unit` | **PASS**（2 files / 9 passed / 0 failed / 0 skipped） |
| TypeScript 类型检查 + Vite 生产构建 | `pnpm --dir web build` | **PASS**（`vue-tsc --noEmit` + `vite build` exit 0） |
| Java 17 编译与全量单测（含 `WebAppAssetsTest`） | `mvn -B -Dmaven.compiler.release=17 verify` | **PASS**（`Tests run: 74, Failures: 0, Errors: 0, Skipped: 0`） |
| Playwright 桌面（`1440×900`）与窄屏（`390×844`）功能回放 | `DS_WEB_BASE_URL=http://127.0.0.1:19788 DS_LIVE_BASE_URL=http://127.0.0.1:19788 pnpm --dir web test:e2e` | **PASS**（`8 passed / 0 failed / 0 skipped`，含离线契约回放 6 条 + 实机 `ControlServer --web` 同源 `/sim/v2` 全 8 模块遍历 2 条） |
| 既有 204 条设备能力 Mock 契约双轮回归 | `bash scripts/mock-contracts.sh -Dmaven.compiler.release=17` | **PASS**（Round 1 & Round 2 均 `204/204`，TSV SHA-256 `2328fbcdc9df6a15181f0529704341f127222f4ef7464271a6bee090785b4ffd`） |
| DS2 冻结契约完整性 | `cd docs/contracts/product-v1 && sha256sum -c SHA256SUMS` | **PASS**（`55/55 OK`） |

## 4. 验收边界与未测项

- 本次功能回放按仓库规范不执行视觉像素比对；
- 未执行真实外网 SIP/ONVIF/RTSP 设备联调、Voglander 跨仓同窗联调与 Docker Compose 真实容器构建（由 GitHub Actions `build.yml` 在 PR 上独立执行）。
