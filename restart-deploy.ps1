<#
.SYNOPSIS
  停服后一键替换 jar，可选自动重启服务端。

.DESCRIPTION
  服务器跑着的时候 jar 被 Java 进程独占（Windows 文件锁），
  File.Replace / Move / Delete 三种方式全部会失败（已实测）。
  所以流程只能是：等进程退出 -> 替换 -> 需要的话再拉起来。

  用法：
    .\restart-deploy.ps1            等服停 -> 替换 -> 不重启
    .\restart-deploy.ps1 -Restart   等服停 -> 替换 -> 自动开服

  你只需要在服务器控制台敲 stop，剩下交给脚本。
#>
param(
    [switch]$Restart,
    [string]$ServerDir = "C:\Users\lenovo\Desktop\粘液空岛整合包\server",
    [string]$ServerJar = "leaf-26.3-39.jar",
    [int]$WaitSeconds = 180
)

$ErrorActionPreference = "Stop"

function Get-ServerProcess {
    Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -match [regex]::Escape($ServerJar) }
}

$proc = Get-ServerProcess
if ($proc) {
    Write-Host "服务端仍在运行（PID $($proc.ProcessId -join ',')）。"
    Write-Host "请在服务器控制台输入 stop，脚本会等它自己退出（最多 $WaitSeconds 秒）..."
    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    while ((Get-Date) -lt $deadline) {
        if (-not (Get-ServerProcess)) { break }
        Start-Sleep -Seconds 2
    }
    if (Get-ServerProcess) {
        Write-Host "等待超时，服务端还没退出。为免丢档不强制结束进程，请手动处理后重跑。"
        exit 1
    }
    Write-Host "服务端已正常退出。"
} else {
    Write-Host "服务端已停。"
}

& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "deploy.ps1")

if ($Restart) {
    Write-Host ""
    Write-Host "启动服务端..."
    Start-Process -FilePath "java" -ArgumentList @("-Xmx4G", "-jar", $ServerJar, "nogui") -WorkingDirectory $ServerDir
    Write-Host "已拉起服务端（新窗口）"
} else {
    Write-Host ""
    Write-Host "未重启服务端。需要开服请手动启动，或下次带 -Restart 参数。"
}
