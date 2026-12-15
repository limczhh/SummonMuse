# SummonMuse

LSPosed 模块：HyperOS 长按电源键与语音唤醒唤起 Muse 数字助理，替代超级小爱。长按电源键唤醒时直接进入文字输入并弹出键盘。

## 原理

- Hook `ShortCutActionsUtils#launchVoiceAssistant` 的 `long_press_power_key` 及 PhoneWindowManager 中小爱/助理相关方法，拦截电源键长按
- 拦截 `com.miui.voicetrigger` 与 `com.miui.voiceassist` 的语音唤醒触发与预唤醒通知，通过广播交由 `system_server` 唤起 Muse（支持默认与自定义唤醒词；连说指令不会传递给 Muse）
- 小爱 `power_wakeup` 偏好恒为 false，阻止它抢回电源键
- 默认助理设置指向 Muse 的 VoiceInteractionService，并拦截开机时系统回写
- 调用 `IVoiceInteractionManagerService.showSessionForActiveService` 显示 Muse 自己的助理会话（invocation_type=6，原生电源键路径）

## 使用前提

- HyperOS（小米 15 Ultra / HyperOS 4 实测），LSPosed API 101+，作用域 `system` + `com.miui.voiceassist` + `com.miui.voicetrigger` + `com.facebook.aura`
- 设置 → 辅助功能 → 快捷手势，开启「长按电源键唤起超级小爱」
- 如需语音唤醒：在系统设置中开启语音唤醒（默认及自定义唤醒词均会唤起 Muse；唤醒后等待 Muse 界面出现再说话，连说指令不传递）
- 给 Muse 应用授予「后台弹出界面」权限
- 如需锁屏唤醒：给 Muse 应用开启「锁屏显示」权限
- （可选，推荐）给 Muse 应用开启「自启动」，省电策略设为「无限制」

## 构建

`./gradlew :app:assembleDebug`
