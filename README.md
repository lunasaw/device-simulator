# device-simulator
基于独立的 SIP Proxy 与 ONVIF Proxy 构建的设备模拟平台，支持任意数量的 ONVIF、GB28181 模拟设备注册，以及设备参数、状态和媒体数据的全量模拟上报。

### Native Sip-Proxy console

The loopback console separates the simulator baseline from **Native TCP acceptance**. In that mode, open **New load test** to review the pinned SIP defaults and select the 128-device smoke or the 10,000 independent TCP profile. The native mode is opt-in and addresses are not supplied by browser clients; see [host setup, evidence and verification](loadtest/native-sip/README.md) and the [implementation checklist](docs/superpowers/plans/2026-12-08-native-pressure-console.md).
