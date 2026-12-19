# 验收标准、入口与报告

## 项目验收偏好

本项目及其配套 SDK 改动以 Mock 契约测试为验收依据。覆盖约定的成功、错误、状态变化和隔离行为，契约通过即验收通过。默认不启动真实设备、服务、联调、媒体收发或压测。真实环境验证仅在用户另行明确要求时执行。记录契约版本、执行轮次、通过、失败与跳过项，空选和未执行不计通过。报告标明 Mock 范围，避免将契约结果写成实机、性能或平台兼容性结论。

## 可选的专项验证参考

仅在另行要求专项验证时，按变更影响选最小集合，先登记候选 SHA、能力 ID、用例、依赖版本和可判定的终点。小缺陷不默认整套回归。下列层级可组合，无关层写不适用及理由。Voglander 对接另按工作区 Apifox 版本、前后端权限和独立验收规范执行。

| 层级 | 输入和操作 | 必看证据 |
| --- | --- | --- |
| 单元 | 固定时钟、模板、边界值 | 确定性输出、无副作用拒绝 |
| 报文构造和解析 | 正反样本、字符集、同名字段、截断 | 独立解析的真实字节、字段值和受影响版本 |
| 状态机 | 重复、取消、截止和旧代回调 | 状态序列、版本及一次释放 |
| 独立对端 | 真实 UDP/HTTP/TCP，核对身份及内容 | 对端原始观察的脱敏摘要，非内部计数 |
| [CLI 与 Web](entrypoints.md) | 同一配置与动作、条件等待、失败、刷新和重试 | 状态读回、退出码、同一采样的指标一致、无重复副作用 |
| 真实媒体 | 收包、解复用、解码 | 逐流帧、机位、时间、实际轨道 |
| Docker | 空卷、冷启动与同卷重启 | 镜像摘要、监听、设备可达、恢复与退出 |
| Voglander | 已授权隔离候选的真实业务 | 平台状态、媒体回调和消费者证据分别判定 |
| 故障恢复 | 故障命中、撤销和重跑 | 对照组、异常和恢复后新证据 |
| 性能与长稳 | 逐档爬坡和独立采样 | 完整分母、窗口、尾延迟、资源曲线 |
| 回收 | 正常和中断均停止 | 对端离线、流会话、端口、线程、进程及重启 |

## 当前可执行入口

在本仓干净临时副本执行。需要 JDK 17、Maven、Python 3；媒体需 FFmpeg、FFprobe、lavfi、libx264 和 setts。仅按影响选择命令。确认 JAVA_HOME 与 PATH 一致。测试运行器参数见 [POM](../../pom.xml)。

```sh
mvn -B -Dmaven.compiler.release=17 -Dtest=GbEngineTest test
mvn -B -Dmaven.compiler.release=17 -Dtest=OnvifEngineTest test
mvn -B -Dmaven.compiler.release=17 -Dtest=LabLiveDispatcherTest,LocalPsFixtureProviderTest test
mvn -B -Dmaven.compiler.release=17 -Dtest=CoordinatorTest,NativeRunsTest test
mvn -B -Dmaven.compiler.release=17 -P live-smoke -Dtest=SingleGbOptionsTest -Dit.test=SingleGbLifecycleIT verify
mvn -B -Dmaven.compiler.release=17 -P live-smoke -Dtest=LocalPsFixtureProviderTest -Dit.test=SingleGbLiveIT verify
```

需要打包全链时才执行 `mvn -B -Dmaven.compiler.release=17 -P live-smoke clean verify`。检查 target/surefire-reports 和 target/failsafe-reports 实际方法、失败、错误、跳过。仅在临时目录清洁构建。构建后配置 Playwright 与支持 H.264 的浏览器，`node scripts/browser-single-gb.mjs` 启动自带对端。配对路径另读 [PR4 步骤](../onvif-paired-pr4.md)。现有 32 台检查在已获资源许可且构建完成后可用以下入口单独执行。

```sh
java -cp 'target/classes:target/test-classes:target/lib/*' io.github.lunasaw.devicesimulator.onvif.OnvifScaleCheck
```

Docker 仅在获准且独占的临时项目执行[统一控制台验收](../../README.md#统一控制台验收)，先确认 18092 空闲、镜像与卷归属，验冷启动、手动注册与原生小档并行、注销及报告，再仅关闭该实例。Linux 基线流程见 [CI](../../.github/workflows/build.yml)，其中清卷仅适用于一次性 runner。新入口已实现 CLI、共享指标页及故障开关，双协议共享仍有 SDK 缺口。现状见[候选报告](device-report.md)，同版本大档另行验证。

## 结果记录

每条 TC 只选组手册中直接相关的前提、操作、负例、独立取证和清理，加上能力行独有断言执行。纯目录查询无需同时验证回放、下载或媒体。只记录实际覆盖的 TC。空选、跳过、旧报告、Mock、单独 HTTP/SIP 200、SDK 返回、地址、预览或控制台成功均不足。故障用例的预期失败与业务健康结果分开。

由外部测试工具记录候选与环境摘要、用例与本轮标识、开始和结束 UTC、测试命令与实际数、预期和实际、脱敏证据路径及摘要、清理前后差异、失败首现场、重试结果、未覆盖与下一步。对模拟器、平台、媒体、资源回收分别标通过、失败、未验证或不适用。未知与失败保留证据，禁止删标记强行重试。
