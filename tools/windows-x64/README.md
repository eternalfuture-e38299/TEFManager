# Terraria Windows x64 兼容副本

需要 Windows x64、.NET 10 桌面运行时（x64）、已登录的 Steam 客户端和网络连接。已实测 Steam 版 Terraria 1.4.6.2 客户端。

在 TEFManager 中选择「添加本地游戏」，选中 Steam 安装目录里的 `Terraria.exe`，勾选「生成 Windows x64 兼容副本」。管理器会从上游下载并校验 FNA(来自tModLoader)、Steamworks 和 NuGet 依赖。FNA 也可选择本机兼容版本 tModLoader 的 `Libraries/FNA/1.0.0/FNA.dll`。生成的副本与独立的 `Saves` 目录位于管理器数据目录下的 `windows-x64`。

已有副本启动时直接使用其现有文件。同一份原版游戏重复导入时会复用已有副本。

兼容副本仅用于客户端。服务端继续使用普通桌面导入流程。当前副本暂不支持显示器切换、无边框模式、外设 RGB 和运行时着色器编译。

## 构建工具包

使用 .NET 10 SDK，在 `TEFManager` 目录下运行以下命令。提供兼容版 tModLoader 的 `FNA.dll` 和对应版本的 Windows x64 TEFKernel。

```powershell
dotnet msbuild tools/windows-x64/Build-Tools.proj "-p:FnaDll=C:\path\to\FNA.dll" "-p:KernelDll=C:\path\to\libtefkernel.windows.x86_64.dll"
```

`windows-x64-tools.zip` 包含修补器和 SDL 窗口适配库。`tefloader.zip` 的 `net10.0-windows/` 目录包含 x64 TEFLoader，`tefkernel.zip` 包含 x64 TEFKernel。第三方 DLL 在生成副本时下载或从所选的 tModLoader 安装目录提取。
