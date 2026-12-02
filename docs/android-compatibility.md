# 轻录 1.2 · Android 7.0–17 兼容核查矩阵

构建配置为 `minSdk 24`、`targetSdk 36`。表中“静态核查”包括源码分支与 Android API 文档核对。安装包通过 `lintRelease`、资源和签名检查，API 35 模拟器完成 1.1 到 1.2 的覆盖安装。厂商硬编、系统中断和 PSS 数据留待实机验证。

| 系统 | API | 静态核查 | 需实机验证 |
| --- | --- | --- | --- |
| Android 7.0–7.1 | 24–25 | 按 OMX/C2 名称排除已知软编。沿用 API 23+ 的可取消 PCM 读取模式。屏幕配麦克风或静音。 | 老款 OMX 异形屏、停止后 MP4 回放 |
| Android 8.0–8.1 | 26–27 | 从可见授权 Activity 启动前台录制。通知渠道与悬浮窗类型沿用 API 26 守卫。 | 悬浮快捷录制、旧机编码协商 |
| Android 9 | 28 | 沿用名称过滤与旧驱动参数回退。APK V1、V2、V3 均验证。 | 麦克风、暂停续录、覆盖安装 |
| Android 10 | 29 | 硬编和软编标志、禁 B 帧和系统内录从本级启用。内录或双录采集失败时保留可用画面。 | 内录来源授权、双录同步 |
| Android 11 | 30 | 当前屏幕尺寸使用已保护的 WindowMetrics 路径。录制参数可回退到编码器声明的像素对齐。 | 异形屏和不同横竖屏尺寸 |
| Android 12–12L | 31–32 | 录制从可见界面发起。主界面模糊仅在支持的版本创建并在隐藏时裁剪。 | 悬浮启动、平板大屏和横屏 |
| Android 13 | 33 | 保留通知权限分支及系统单独应用语言设置。安装包含 11 种界面语言。 | 拒绝通知后录制及系统语言切换 |
| Android 14 | 34 | 每次新授权后启动对应类型的前台服务，再获取投屏对象、注册回调并创建一次虚拟屏。撤回、首样和尺寸回调按会话区分。 | 重复授权、单应用共享、启动时撤回 |
| Android 15 | 35 | 系统投屏中断走同一安全封尾。具体系统行为随 QPR 和厂商实现而异。 | 状态栏芯片停止、锁屏、其他投屏抢占 |
| Android 16 | 36 | 核对编译和目标 API。分辨率按用户档位、屏幕尺寸与硬编能力协商。采集区域变化沿用当前编码轨道，系统按比例适配。 | 游戏切换、分屏或旋转后的画面与黑边 |
| Android 17 | 37 | 核对适用于所有应用的媒体投屏生命周期及内存限制。按会话分配缓冲，结束时释放引用。 | 真机全流程、内存限制和多次录制后的 PSS |

- 老驱动拒绝调优参数时，以新编码器实例用基础参数重试。随后尝试硬件 AVC、较低档位、较低帧率与编码器声明的对齐。全部失败时显示本地化提示，用户可改用较低分辨率或仅录音。
- 停止时唤醒 PCM 读取线程并结束 AAC 输入。读取使用 SDK 的非阻塞模式，编码回调与 MP4 I/O 分离。应用可处理常规系统中断，厂商 native 调用和存储卡死仍需实机覆盖。
- 压缩视频缓冲随实际码率分配，通常覆盖约 0.8 秒，范围 1–4 MiB。AAC 至多 128 KiB。编码器、虚拟屏、AudioRecord 和系统合成的内存由设备决定。停止后立即解除池引用，实际 PSS 的回落由 Android 分配器决定。

[Android 媒体投屏](https://developer.android.com/media/grow/media-projection) · [13 应用语言](https://developer.android.com/guide/topics/resources/app-languages) · [15 投屏状态栏芯片](https://developer.android.com/about/versions/15/behavior-changes-all#media-projection-status-bar-chip) · [17 应用内存限制](https://developer.android.com/about/versions/17/behavior-changes-all#app-memory-limits)
