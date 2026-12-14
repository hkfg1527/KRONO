# Wrist Agent

面向 Wear OS 圆形手表的 Material 3 Expressive 语音与多模态 AI 助手应用。

## 核心能力

- **三键交互与双翼形变**：底栏主语音球支持长按（340ms）/单击语音起录、上滑（38dp）进入设置、横滑（22dp）以 AGSL SDF 融球过渡展开左翼文字/图片输入与右翼会话/模型抽屉。
- **Material 3 Expressive 与动态取色**：全面接入 `WearMaterialTheme`、`MotionScheme.expressive()` 与莫奈动态色，支持 M3E 与终端两套设置外观及全端无裁切圆屏适配（192dp / 233dp / 240dp）。
- **多模态识图与工具链**：内置 `ImageAttachmentProcessor`（768px 降采样、<=512KB JPEG 压缩、历史旧图自动剥离）与子代理/工具调用审批滑轨（85% 左滑放行）。
- **网页端控制台**：手机或电脑浏览器可管理服务商、模型、工具和偏好。手表「连接」里可修改当前模型的显示名和思考等级原值，显示名不会替换请求中的模型 ID。自定义等级仅对支持 `reasoning_effort` 的接口生效。
- **工具与安全**：在手表上选择严格、标准或专家审查。选择「风险确认」后按等级审查，选择「全部确认」会优先逐次询问。沙箱范围单独设置。

## 构建与测试

```powershell
.\gradlew.bat :wear:testDebugUnitTest
.\gradlew.bat :wear:assembleRelease
```

- 模块：`wear`（minSdk 33 / targetSdk 37）
- 协议：MIT，见 [LICENSE](LICENSE)
