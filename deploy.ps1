<#
.SYNOPSIS
  把构建产物部署到服务器 plugins 目录，jar 被占用时也能替换。

.DESCRIPTION
  按「最省事 → 最粗暴」三级降级：
    1. File.Replace —— NTFS 原子替换，最快，无需删旧文件
    2. Rename 旧 jar + Copy 新 jar —— Java 的 ZipFile 在 Windows 上带
       FILE_SHARE_DELETE，改名通常能成功（删不掉但能挪走）
    3. Remove + Copy —— 最后手段，要求句柄已释放

  注意：替换只影响磁盘文件。Bukkit 不会热加载插件 jar，
  **必须重启服务端**新版本才会生效。
#>
param(
    [string]$ServerPlugins = "C:\Users\lenovo\Desktop\粘液空岛整合包\server\plugins",
    [string]$ProjectDir    = "C:\Users\lenovo\Desktop\TangranTech-Plugin-main"
)

$ErrorActionPreference = "Stop"

# 定位构建产物
$src = Get-ChildItem "$ProjectDir\build\libs" -Filter "TangranTech-*.jar" |
       Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $src) { throw "找不到构建产物，先跑 build.bat" }

$dst = Join-Path $ServerPlugins $src.Name
Write-Host "源: $($src.FullName)  ($([math]::Round($src.Length/1MB,2)) MB, $($src.LastWriteTime))"
Write-Host "目标: $dst"

# 1) 清掉其它版本的 TangranTech jar（避免重复加载）
Get-ChildItem $ServerPlugins -Filter "TangranTech-*.jar" |
    Where-Object { $_.Name -ne $src.Name } |
    ForEach-Object {
        try { Remove-Item $_.FullName -Force -ErrorAction Stop; Write-Host "  删除旧版 $($_.Name)" }
        catch { Write-Host "  旧版 $($_.Name) 被占用，改名为 .old"
                try { Move-Item $_.FullName "$($_.FullName).old" -Force -ErrorAction Stop } catch {} }
    }

# 2) 替换（按实测成功率排序）
#    实测：服务器运行中，Copy-Item -Force 能覆盖（Java 的 jar 句柄允许写入共享），
#    File.Replace / Move-Item 都会被拒绝 —— 所以直接走 Copy。
$done = $false

try {
    Copy-Item $src.FullName $dst -Force -ErrorAction Stop
    Write-Host "  ✅ 已覆盖 $($src.Name)"
    $done = $true
} catch {
    Write-Host "  直接覆盖失败: $($_.Exception.Message.Split([char]10)[0])"
}

if (-not $done) {
    # 兜底：改名旧 jar（极少数情况下 Copy 也不行，但改名可以）
    try {
        $bak = "$dst.old-$(Get-Date -Format 'HHmmss')"
        Move-Item $dst $bak -Force -ErrorAction Stop
        Copy-Item $src.FullName $dst -Force -ErrorAction Stop
        Write-Host "  ✅ 改名+复制成功，旧文件留在 $([System.IO.Path]::GetFileName($bak))"
        $done = $true
    } catch {
        Write-Host "  改名也失败: $($_.Exception.Message.Split([char]10)[0])"
    }
}

if (-not $done) {
    Write-Host "  ❌ 部署失败：jar 被独占，需要先停服"
    exit 1
}

Write-Host ""
Write-Host "提醒：jar 换掉只影响磁盘文件。Bukkit 不热加载插件 jar，必须重启服务端才生效。"

# 顺手清理历史遗留的 .old / .bak
Get-ChildItem $ServerPlugins -Filter "TangranTech*.old-*" -ErrorAction SilentlyContinue |
    Where-Object { $_.LastWriteTime -lt (Get-Date).AddMinutes(-5) } |
    ForEach-Object { try { Remove-Item $_.FullName -Force -ErrorAction Stop } catch {} }

# 3) 报告最终状态
Write-Host ""
Write-Host "当前 plugins 里的 TangranTech："
Get-ChildItem $ServerPlugins -Filter "TangranTech*" |
    Select-Object Name, @{n='MB';e={[math]::Round($_.Length/1MB,2)}}, LastWriteTime |
    Format-Table -AutoSize
