# 云电脑验收（开发记录）

- 当前是实现候选，未达成正式发布门槛；不使用 Mac/堡垒机或现有生产服务。
- 核心状态机测试：3×20,000 内部初始化/销毁、混跑状态转换和远端未知保留。这里使用可控内存替身，不是 SIP 容量验证。
- 真实无头 Chrome 在 390px 下通过隔离 API fixture 的 UI 验证；不等同真实后台浏览器链路。
- ONVIF 小档基于已发布 Onvif-Proxy 0.1.2；参见 onvif-engine.md。稳定身份、共享传输、组播、1,000 台档和真实媒体仍须专项验证。
- 实际 SIP 数据由独立 Sip-Proxy 对端校验。运行 scripts/accept-sip-lab.py，保留 run.jsonl、候选提交与资源参数。只有产生通过证据后才能宣告对应档通过。
- 云电脑当前未发现 Docker CLI/daemon，Linux Compose 候选和 GitHub CI 是独立证据，不能拿 Java 直接运行替代镜像验收。
