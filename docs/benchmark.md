# 测速与内存采样

在 Windows 的 PowerShell 中运行。需要 `adb`、已开启 USB 调试的 Android 设备，并将两份 PowerShell 脚本放在同一目录。正常采样时，脚本通过提示对齐素材库、剪辑页、录制和停录的时间点。

```powershell
.\scripts\Measure-QingLu-1.2.ps1 -Label qinglu12 -TargetFps 120
.\scripts\Measure-QingLu-1.2.ps1 -Label qinglu12_memory -TargetFps 120 -Cycles 5 -MediaWalk
```

比较两个版本时使用相同的设备、游戏场景、录制档位和初始温度。把 `-TargetFps` 设为游戏锁定的帧率。连接多个设备时用 `-Serial` 选择平板。如果游戏有多个活跃 SurfaceView，用 `-Layer` 指定实际游戏图层。

每次运行保存 `report.json` 和原始采样。游戏帧时间来自 SurfaceFlinger 图层呈现事件，输出 P95、P99 和长帧比例。硬件合成快照含各显示的 HWC 或 CLIENT 图层记录。内存记录包含 Java Heap、Native Heap、Graphics 和 TOTAL PSS，覆盖录制期间与保存后 15 秒、60 秒。厂商未提供的字段留空。可用的 Debug 会话信息另外记录队列和停录分段。

仅抓当前内存和合成快照时使用 `-Mode Snapshot`。
