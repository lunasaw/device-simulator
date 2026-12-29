# 调试人物素材交接

`SourceCatalog` 是设备模拟器内置的安全素材目录。它只接受已登记的合成引用，不读取宿主文件路径或远程 URL。

默认素材为：

- `person-absent`，引用 `synthetic:person-absent`
- `person-present`，引用 `synthetic:person-present`

Voglander 通过现有设备、通道和快照边界取得素材。启动一个 v2 实例后，调用 `V2Application#sourceCatalog()`：

```java
app.sourceCatalog().bind("S1", deviceId, "C1", "main", "person-present");
app.sourceCatalog().bind("S1", deviceId, "C1", "sub", "person-absent");
```

随后复用原有 `/sim/v2/scenes/{sceneId}/devices/{deviceId}/channels/{channelId}/snapshot`。查询参数 `stream=MAIN|SUB` 分别读取主辅绑定，未绑定时使用 `person-absent`。需要保持会话隔离时先调用 `openSession`，再用该会话读取 `snapshot`，素材切换不会改变旧会话的 `assetId` 和 `generation`。自定义 PreviewStreamGateway 仍保留原有未绑定快照行为。

绑定前会校验设备、通道、码流角色和素材摘要。校验失败不会覆盖原绑定。素材快照返回内容摘要和素材代际，便于运行时把 `imageAssetRef` 与证据关联起来。

本目录当前只在实例内存中维护绑定。真实设备、跨进程持久化、远程素材和 FFmpeg 性能均不在本期范围。
