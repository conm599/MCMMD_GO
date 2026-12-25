# MMD GO 1.1.01（Minecraft 26.2）

> 本次为 **Minecraft 26.2 专属性能优化小版本**（兼容说明：内部 Mod ID 仍保持 `mmdskin`，原有配置、模型目录与存档完全兼容）。

## 本次更新内容

### 26.2 渲染热路径性能优化（对齐 26.3 / 26.4 低风险高收益优化）
- **新增 `SubmitState` 渲染状态去重**：在 `MmdGpuDrawDevice` 与 `MmdIrisCompatBatch` 中跳过重复的 `setPipeline`、`DynamicTransforms`、`Sampler0/1/2`、`setVertexBuffer` 与 `setIndexBuffer` 绑定，并一次性缓存 `overlayView` / `lightmapView`，大幅减少多材质高模同屏时的 GL 状态切换开销。
- **切换管线状态保护与索引类型校验**：在切换 `RenderPipeline` 时自动重置 `lastTransform` / `lastSampler0` / `lastOverlay` / `lastLightmap`，索引去重同时校验 `lastIndexType`，确保多管线与光影混绘安全。
- **`PreparedDraw` 缓存 `GpuTextureView`**：在 `prepare()` 阶段只解析一次纹理视图，避免每个 draw 在 `submit()` 中重复查询 `textureViews` `IdentityHashMap`。
- **按需跳过全屏深度快照拷贝**：新增 `lastWorldFrameHadBypassDraws` 判断，在开启「兼容 Iris / Oculus 光影」且上一世界帧没有绕过绘制时，直接跳过 `snapshotPreTranslucentDepth()` 的全屏 `copyTextureToTexture` 与额外 `CommandEncoder.submit()`；关闭兼容开关或存在 `bypassDraws` 时仍照常执行深度快照，避免水下身体被裁切。

## 构建产物
- `MMD-GO-fabric-1.1.01-26.2.jar`
- `MMD-GO-fabric-1.1.01-26.2-universal.jar`
