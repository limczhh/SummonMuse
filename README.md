# SummonMuse

LSPosed 模块：HyperOS 长按电源键唤起 Muse 数字助理，替代超级小爱。

## 原理

- Hook `ShortCutActionsUtils#launchVoiceAssistant` 的 `long_press_power_key` 及 PhoneWindowManager 中小爱/助理相关方法，拦截电源键长按
- 小爱 `power_wakeup` 偏好恒为 false，阻止它抢回电源键
- 默认助理设置指向 Muse 的 VoiceInteractionService，并拦截开机时系统回写
- 调用 `IVoiceInteractionManagerService.showSessionForActiveService` 显示 Muse 自己的助理会话（invocation_type=6，原生电源键路径）

## 使用前提

- HyperOS（小米 15 Ultra / HyperOS 4 实测），LSPosed API 101+，作用域 `system` + `com.miui.voiceassist`
- 设置 → 辅助功能 → 快捷手势，开启「长按电源键唤起超级小爱」
- 给 Muse 应用授予「后台弹出界面」权限
- （可选，推荐）给 Muse 应用开启「自启动」，省电策略设为「无限制」

## 构建

`./gradlew :app:assembleDebug`
