<#
.SYNOPSIS
  本地漫画一键发版脚本。

.DESCRIPTION
  流程：升版本号（versionCode 自动 +1）→ 编译 release → 复制到 dist/ 并只保留最新两个安装包
  → 计算大小与 SHA-256 → 更新 README（顶部版本信息、使用说明、版本记录、历史版本表、保留策略）
  → 本地提交 →（加 -Publish 时）推送 main、创建/更新 GitHub Release 并上传 APK。

.EXAMPLE
  # 只做本地发布物（不推送、不建 Release）
  .\tools\release.ps1 -Version 2.2 -Summary "一句话说明" -NotesFile .\notes-v2.2.md

  # 完整发布：构建、提交、推送并创建 GitHub Release
  .\tools\release.ps1 -Version 2.2 -Summary "一句话说明" -NotesFile .\notes-v2.2.md -Publish

  # 已经构建过，只复用 APK 重新走 README / 发布流程
  .\tools\release.ps1 -Version 2.2 -Summary "一句话说明" -SkipBuild -Publish
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$Summary = '',
    [string]$Notes = '',
    [string]$NotesFile = '',
    [switch]$SkipBuild,
    [switch]$Publish,
    [switch]$NoCommit,
    [string]$GradleBat = '',
    [string]$BuildProject = '',
    [string]$RepoRoot = ''
)

$ErrorActionPreference = 'Stop'
try {
    [Console]::OutputEncoding = [Text.Encoding]::UTF8
    $OutputEncoding = [Text.Encoding]::UTF8
} catch { }

function Fail([string]$Message) {
    throw $Message
}

function Find-LineIndex($lines, [string]$pattern, [int]$startAt = 0) {
    for ($i = $startAt; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match $pattern) { return $i }
    }
    return -1
}

# ---------- 1. 定位仓库与解析参数 ----------
if (-not $RepoRoot) { $RepoRoot = Split-Path -Parent $PSScriptRoot }
$root = (Resolve-Path -LiteralPath $RepoRoot).Path
Set-Location -LiteralPath $root

$gradlePath = Join-Path $root 'app\build.gradle.kts'
$readmePath = Join-Path $root 'README.md'
$distDir = Join-Path $root 'dist'
$apkOut = Join-Path $root 'app\build\outputs\apk\release\app-release.apk'
if (-not (Test-Path -LiteralPath $gradlePath)) { Fail "找不到项目文件：$gradlePath" }
if (-not (Test-Path -LiteralPath $readmePath)) { Fail "找不到 README：$readmePath" }

$ver = $Version.Trim()
if ($ver.StartsWith('v') -or $ver.StartsWith('V')) { $ver = $ver.Substring(1) }
if ($ver -notmatch '^[0-9]+\.[0-9]+(\.[0-9]+)?$') { Fail "版本号格式不对：$Version（示例：2.2 或 v2.2）" }
try { [void][version]$ver } catch { Fail "版本号无法解析：$Version" }
$tag = "v$ver"
$apkName = "本地漫画-v$ver-release.apk"
$distApk = Join-Path $distDir $apkName

if ($NotesFile) {
    $nf = $NotesFile
    if (-not [IO.Path]::IsPathRooted($nf)) { $nf = Join-Path $root $nf }
    if (-not (Test-Path -LiteralPath $nf)) { Fail "找不到 Release 说明文件：$nf" }
    $notesText = [IO.File]::ReadAllText((Resolve-Path -LiteralPath $nf).Path, [Text.Encoding]::UTF8).TrimStart([char]0xFEFF).Trim()
} elseif ($Notes) {
    $notesText = $Notes.TrimStart([char]0xFEFF).Trim()
} else {
    $notesText = ''
}
if (-not $Summary) {
    $firstLine = ($notesText -split "`r?`n" | Where-Object { $_.Trim() } | Select-Object -First 1)
    if ($firstLine) { $Summary = ($firstLine -replace '^[#>\-\*\s]+', '').Trim() }
}
if (-not $Summary) { Fail '请用 -Summary 提供一句话更新说明（或通过 -Notes / -NotesFile 提供说明内容）' }
$summaryCell = (($Summary -replace '\s+', ' ') -replace '\|', '\|')

$existingTag = @(& git tag --list $tag 2>$null)
if ($existingTag.Count -gt 0 -and -not $Publish) {
    Fail "本地已存在 tag $tag（该版本已发布过）。如果只是重发，请加 -Publish；如果要发新版本，请更换 -Version。"
}

# ---------- 2. 读取版本号并决定新 versionCode ----------
$gradleBytes = [IO.File]::ReadAllBytes($gradlePath)
$gradleHasBom = ($gradleBytes.Length -ge 3 -and $gradleBytes[0] -eq 0xEF -and $gradleBytes[1] -eq 0xBB -and $gradleBytes[2] -eq 0xBF)
$gradleText = [Text.Encoding]::UTF8.GetString($gradleBytes)
if ($gradleHasBom) { $gradleText = $gradleText.TrimStart([char]0xFEFF) }

$mName = [regex]::Match($gradleText, 'versionName\s*=\s*"([^"]+)"')
$mCode = [regex]::Match($gradleText, 'versionCode\s*=\s*(\d+)')
if (-not $mName.Success -or -not $mCode.Success) { Fail '无法从 app/build.gradle.kts 读取 versionCode / versionName' }
$curName = $mName.Groups[1].Value
$curCode = [int]$mCode.Groups[1].Value
if ($SkipBuild) {
    if ($curName -ne $ver) { Fail "-SkipBuild 要求 app/build.gradle.kts 已经是版本 $ver（当前 $curName）；首次构建请不要加 -SkipBuild" }
    if (-not (Test-Path -LiteralPath $distApk)) { Fail "-SkipBuild 需要 dist 里已存在 $apkName" }
    $newCode = $curCode
} elseif ($curName -eq $ver) {
    $newCode = $curCode
} else {
    $newCode = $curCode + 1
}

# ---------- 3. 先检查 README 结构（避免构建完才发现匹配不到） ----------
$readmeBytes = [IO.File]::ReadAllBytes($readmePath)
$readmeHasBom = ($readmeBytes.Length -ge 3 -and $readmeBytes[0] -eq 0xEF -and $readmeBytes[1] -eq 0xBB -and $readmeBytes[2] -eq 0xBF)
$rawReadme = [Text.Encoding]::UTF8.GetString($readmeBytes)
$nl = "`n"
if ($rawReadme.Contains("`r`n")) { $nl = "`r`n" }
$readmeText = $rawReadme.Replace("`r`n", "`n")
if ($readmeHasBom) { $readmeText = $readmeText.TrimStart([char]0xFEFF) }

$anchors = @(
    @{ Name = '顶部「体积」行'; Pattern = '(?m)^- 体积：release 安装包约 \*\*\d+ KB\*\*' },
    @{ Name = '顶部「当前版本」行'; Pattern = '(?m)^- 当前版本：' },
    @{ Name = '顶部「安装包位置」行'; Pattern = '(?m)^- 安装包位置：' },
    @{ Name = '使用说明「1. **安装**」行'; Pattern = '(?m)^1\. \*\*安装\*\*：.*（或使用仓库内的' },
    @{ Name = '「## 六、版本记录」'; Pattern = '(?m)^## 六、版本记录\s*$' },
    @{ Name = '「### 历史版本（保留可下载）」'; Pattern = '(?m)^### 历史版本（保留可下载）\s*$' },
    @{ Name = '「> 安装包保留策略：」'; Pattern = '(?m)^> 安装包保留策略：' },
    @{ Name = '「v1.7～vX.Y 签名一致」'; Pattern = 'v1\.7～v[0-9][0-9.]* 签名一致' }
)
foreach ($a in $anchors) {
    if ($readmeText -notmatch $a.Pattern) {
        Fail "README 缺少预期内容：$($a.Name)。请检查 README 是否被手动改过，并同步更新 tools/release.ps1 的匹配规则。"
    }
}

# ---------- 4. 编译 release ----------
if (-not $SkipBuild) {
    if (-not $env:JAVA_HOME) {
        if (Test-Path 'E:\AndroidDev\jdk17') { $env:JAVA_HOME = 'E:\AndroidDev\jdk17' } else { Fail '未设置 JAVA_HOME（需要 JDK 17）' }
    }
    if (-not $env:ANDROID_SDK_ROOT -and -not $env:ANDROID_HOME) {
        if (Test-Path 'E:\AndroidDev\sdk') { $env:ANDROID_SDK_ROOT = 'E:\AndroidDev\sdk' } else { Fail '未设置 ANDROID_SDK_ROOT / ANDROID_HOME' }
    }
    if (-not $env:ANDROID_USER_HOME -and (Test-Path 'E:\AndroidDev\.android')) { $env:ANDROID_USER_HOME = 'E:\AndroidDev\.android' }
    if (-not $env:GRADLE_USER_HOME -and (Test-Path 'E:\AndroidDev\gradle-home')) { $env:GRADLE_USER_HOME = 'E:\AndroidDev\gradle-home' }

    $gradleExe = $GradleBat
    if (-not $gradleExe) { $gradleExe = $env:GRADLE_BAT }
    if (-not $gradleExe -and (Test-Path 'E:\AndroidDev\gradle-8.9\bin\gradle.bat')) { $gradleExe = 'E:\AndroidDev\gradle-8.9\bin\gradle.bat' }
    if (-not $gradleExe -or -not (Test-Path -LiteralPath $gradleExe)) { Fail '找不到 Gradle（请用 -GradleBat 指定 gradle.bat）' }

    $gradleProj = $BuildProject
    if (-not $gradleProj) {
        if ($root -match '[^\x00-\x7F]' -and (Test-Path 'E:\AndroidDev\proj')) { $gradleProj = 'E:\AndroidDev\proj' } else { $gradleProj = $root }
    }

    $newGradleText = [regex]::Replace($gradleText, 'versionCode\s*=\s*\d+', ('versionCode = {0}' -f $newCode))
    $newGradleText = [regex]::Replace($newGradleText, 'versionName\s*=\s*"[^"]+"', ('versionName = "{0}"' -f $ver))
    if ($newGradleText -ne $gradleText) {
        [IO.File]::WriteAllText($gradlePath, $newGradleText, (New-Object Text.UTF8Encoding($gradleHasBom)))
        Write-Host "已写入版本号：versionCode $newCode / versionName $ver"
    }

    Write-Host "==> 编译 release（$tag）…"
    & $gradleExe -p $gradleProj :app:assembleRelease --console=plain -q
    if ($LASTEXITCODE -ne 0) { Fail "Gradle 构建失败（退出码 $LASTEXITCODE）" }
    if (-not (Test-Path -LiteralPath $apkOut)) { Fail "构建结束但找不到产物：$apkOut" }

    New-Item -ItemType Directory -Force -Path $distDir | Out-Null
    Copy-Item -LiteralPath $apkOut -Destination $distApk -Force
    Write-Host "已复制安装包：dist\$apkName"
} else {
    Write-Host "跳过构建，复用 dist\$apkName"
}

# ---------- 5. dist 只保留最新两个安装包，并计算大小/哈希 ----------
$distItems = @()
foreach ($f in (Get-ChildItem -LiteralPath $distDir -Filter '本地漫画-v*-release.apk')) {
    if ($f.Name -match '^本地漫画-v([0-9][0-9A-Za-z.\-]*)-release\.apk$') {
        $pv = $Matches[1]
        $parsed = $null
        try { $parsed = [version]$pv } catch { Fail "无法解析 dist 中的版本号：$($f.Name)" }
        $distItems += [pscustomobject]@{ Name = $f.Name; FullName = $f.FullName; Version = $pv; Parsed = $parsed }
    }
}
if (-not ($distItems | Where-Object { $_.Version -eq $ver })) { Fail "dist 中找不到目标安装包：$apkName" }
$sortedDist = @($distItems | Sort-Object -Property Parsed -Descending)
$keepDist = @($sortedDist | Select-Object -First 2)
$keptVersions = @($keepDist | ForEach-Object { $_.Version })
$keptLabels = @($keptVersions | ForEach-Object { 'v' + $_ })
if ($keptVersions[0] -ne $ver) { Write-Warning "dist 里出现了比本次更高的版本 $($keptVersions[0])，请确认版本号是否写错。" }
foreach ($it in @($sortedDist | Select-Object -Skip 2)) {
    Remove-Item -LiteralPath $it.FullName -Force
    Write-Host "已从 dist 移除旧安装包（只保留最新两个）：$($it.Name)"
}

$apkItem = Get-Item -LiteralPath $distApk
$size = [int64]$apkItem.Length
$sha = (Get-FileHash -LiteralPath $distApk -Algorithm SHA256).Hash.ToLowerInvariant()
$shaShort = $sha.Substring(0, 8) + '…' + $sha.Substring($sha.Length - 8)
$inv = [Globalization.CultureInfo]::InvariantCulture
$sizeFmt = $size.ToString('N0', $inv)
$kb = [int][math]::Ceiling($size / 1024.0)

# ---------- 6. 更新 README ----------
$lines = New-Object 'System.Collections.Generic.List[string]'
foreach ($l in ($readmeText -split "`n")) { $lines.Add($l) }

$repoUrl = 'https://github.com/YSKDHDDD/LocalMangaReader'
$downloadUrl = '{0}/releases/download/{1}/LocalMangaReader-{1}.apk' -f $repoUrl, $tag
$tagUrl = '{0}/releases/tag/{1}' -f $repoUrl, $tag

# 6.1 历史版本表：计算新旧版本列表
$histHead = Find-LineIndex $lines '^### 历史版本（保留可下载）\s*$'
if ($histHead -lt 0) { Fail 'README 找不到「历史版本（保留可下载）」小节' }
$sep = -1
for ($i = $histHead + 1; $i -lt $lines.Count; $i++) {
    if ($lines[$i] -match '^\|\s*---') { $sep = $i; break }
}
if ($sep -lt 0) { Fail 'README 历史版本表找不到表头分隔行' }
$rowStart = $sep + 1
$rowEnd = $rowStart
while ($rowEnd -lt $lines.Count -and $lines[$rowEnd].StartsWith('|')) { $rowEnd++ }

$existingHist = @{}
$histOrder = New-Object 'System.Collections.Generic.List[string]'
for ($i = $rowStart; $i -lt $rowEnd; $i++) {
    $line = $lines[$i]
    $firstCell = ((($line.Trim('|')) -split '\|')[0]).Trim()
    if ($firstCell -match 'v([0-9][0-9A-Za-z.\-]*)') {
        $v = $Matches[1]
        if (-not $existingHist.ContainsKey($v)) { $histOrder.Add($v) }
        $existingHist[$v] = $line
    }
}
$allHistVersions = @($histOrder)
if (-not ($allHistVersions -contains $ver)) { $allHistVersions += $ver }
$allHistSorted = @($allHistVersions | Sort-Object @{ Expression = { [version]$_ }; Descending = $true })
$olderVersions = @($allHistSorted | Where-Object { $keptVersions -notcontains $_ })
$olderLabels = @($olderVersions | ForEach-Object { 'v' + $_ })

$newHistRow = '| v{0}（最新） | `dist/本地漫画-v{0}-release.apk`<br>SHA-256 `{1}`（{2} 字节） | [LocalMangaReader-{3}.apk]({4}) | [{3} Release]({5})：{6} |' -f $ver, $shaShort, $sizeFmt, $tag, $downloadUrl, $tagUrl, $summaryCell
$newHistRows = New-Object 'System.Collections.Generic.List[string]'
$newHistRows.Add($newHistRow)
foreach ($v in $allHistSorted) {
    if ($v -eq $ver) { continue }
    $line = $existingHist[$v]
    $line = $line.Replace('（最新）', '')
    if ($keptVersions -notcontains $v) {
        $oldArtifact = '`dist/本地漫画-v' + $v + '-release.apk`'
        if ($line.Contains($oldArtifact)) {
            $line = $line.Replace($oldArtifact, '已从仓库 `dist/` 移除<br>（保留在 GitHub Release）')
        } elseif (-not $line.Contains('已从仓库')) {
            Fail "历史版本表 v$v 的安装包单元格格式无法识别，请检查 README。"
        }
    }
    $newHistRows.Add($line)
}
for ($i = $rowEnd - 1; $i -ge $rowStart; $i--) { $lines.RemoveAt($i) }
$lines.InsertRange($rowStart, $newHistRows)

# 6.2 「六、版本记录」表：追加或更新 vX.Y 行
$recHead = Find-LineIndex $lines '^## 六、版本记录\s*$'
if ($recHead -lt 0) { Fail 'README 找不到「## 六、版本记录」' }
$recStart = -1
for ($i = $recHead + 1; $i -lt $lines.Count; $i++) {
    if ($lines[$i] -match '^\|') { $recStart = $i; break }
    if ($lines[$i].Trim() -ne '') { break }
}
if ($recStart -lt 0) { Fail 'README 版本记录表找不到表头' }
$recEnd = $recStart
while ($recEnd -lt $lines.Count -and $lines[$recEnd].StartsWith('|')) { $recEnd++ }
$recRow = '| v{0} | {1} |' -f $ver, $summaryCell
$recFound = -1
for ($i = $recStart; $i -lt $recEnd; $i++) {
    if ($lines[$i] -match ('^\|\s*v' + [regex]::Escape($ver) + '\s*\|')) { $recFound = $i; break }
}
if ($recFound -ge 0) { $lines[$recFound] = $recRow } else { $lines.Insert($recEnd, $recRow) }

# 6.3 顶部信息、使用说明与保留策略
$prevKept = $null
if ($keptVersions.Count -gt 1) { $prevKept = $keptVersions[1] }
for ($i = 0; $i -lt $lines.Count; $i++) {
    $l = $lines[$i]
    if ($l -match '^- 体积：release 安装包约 \*\*\d+ KB\*\*\s*$') {
        $lines[$i] = ('- 体积：release 安装包约 **{0} KB**' -f $kb)
    } elseif ($l -match '^- 当前版本：') {
        $lines[$i] = ('- 当前版本：**{0}**（`versionCode {1} / versionName {2}`）' -f $tag, $newCode, $ver)
    } elseif ($l -match '^- 安装包位置：') {
        $loc = ('- 安装包位置：`dist/本地漫画-v{0}-release.apk`（最新）' -f $keptVersions[0])
        if ($prevKept) { $loc += ('、`dist/本地漫画-v{0}-release.apk`（仓库内只保留最新两个安装包）' -f $prevKept) }
        if ($olderLabels.Count -gt 0) { $loc += ('；{0} 的安装包保留在 GitHub Releases，可随时下载' -f ($olderLabels -join '、')) }
        $lines[$i] = $loc
    } elseif ($l.StartsWith('1. **安装**：') -and $l.Contains('（或使用仓库内的')) {
        $inner = ('（或使用仓库内的 `dist/` 目录，`本地漫画-v{0}-release.apk` 为最新版' -f $keptVersions[0])
        if ($prevKept) { $inner += ('，`本地漫画-v{0}-release.apk` 为上一版' -f $prevKept) }
        if ($olderLabels.Count -gt 0) { $inner += ('；更早的 {0} 安装包保留在 GitHub Releases' -f ($olderLabels -join '、')) }
        $inner += '）'
        $lines[$i] = [regex]::Replace($l, '（或使用仓库内的[^）]*）', $inner.Replace('$', '$$'))
    } elseif ($l -match '^> 安装包保留策略：') {
        $policy = ('> 安装包保留策略：仓库 `dist/` 只保留最新两个版本（{0}），控制仓库体积；' -f ($keptLabels -join '、'))
        if ($olderLabels.Count -gt 0) {
            $policy += ('{0} 的版本说明与安装包完整保留在 GitHub Releases，下载链接见上表，不删除、不覆盖。' -f ($olderLabels -join '、'))
        } else {
            $policy += '更早版本的版本说明与安装包完整保留在 GitHub Releases，下载链接见上表，不删除、不覆盖。'
        }
        $lines[$i] = $policy
    } elseif ($l -match '^> v1\.7 安装包') {
        $lines[$i] = [regex]::Replace($l, 'v1\.7～v[0-9][0-9.]* 签名一致', ('v1.7～v{0} 签名一致' -f $ver))
    }
}

$newReadme = $lines -join "`n"
if ($nl -ne "`n") { $newReadme = $newReadme.Replace("`n", $nl) }
$origReadme = $rawReadme
if ($readmeHasBom) { $origReadme = $origReadme.TrimStart([char]0xFEFF) }
if ($newReadme -ne $origReadme) {
    [IO.File]::WriteAllText($readmePath, $newReadme, (New-Object Text.UTF8Encoding($readmeHasBom)))
    Write-Host '已更新 README（版本信息 / 版本记录 / 历史版本表 / 保留策略）'
} else {
    Write-Host 'README 无变化'
}

# ---------- 7. 本地提交 ----------
if ($NoCommit) {
    Write-Host '已跳过 git 提交（-NoCommit）'
} else {
    & git add -A
    $porcelain = @(& git status --porcelain)
    if ($porcelain.Count -gt 0) {
        $msgFile = [IO.Path]::GetTempFileName()
        [IO.File]::WriteAllText($msgFile, ('v{0}: {1}' -f $ver, $Summary) + "`n", (New-Object Text.UTF8Encoding($false)))
        & git commit -q -F $msgFile
        $rc = $LASTEXITCODE
        Remove-Item -LiteralPath $msgFile -Force -ErrorAction SilentlyContinue
        if ($rc -ne 0) { Fail 'git commit 失败' }
        Write-Host ('已提交：' + (& git log -1 --oneline))
    } else {
        Write-Host '工作区无变更，跳过提交'
    }
}

# ---------- 8. 推送并创建/更新 GitHub Release ----------
if ($Publish) {
    if ($NoCommit) { Fail '-Publish 不能与 -NoCommit 同时使用（Release 需要指向已推送的提交）' }
    Write-Host '==> 推送到 GitHub main…'
    & git push origin main 2>&1 | ForEach-Object { Write-Host $_ }
    if ($LASTEXITCODE -ne 0) { Fail 'git push 失败' }

    $pyCmd = Get-Command python -ErrorAction SilentlyContinue
    if (-not $pyCmd) { Fail '未找到 python（发布 GitHub Release 需要 Python 3）' }
    $pyScript = Join-Path $PSScriptRoot 'publish_github.py'
    if (-not (Test-Path -LiteralPath $pyScript)) { Fail "找不到发布脚本：$pyScript" }

    $headSha = (& git rev-parse HEAD).Trim()
    $bodyFile = [IO.Path]::GetTempFileName()
    $bodyText = '## 本地漫画 {0}' -f $tag
    $bodyText += "`n`n" + ('**安装包**：`LocalMangaReader-{0}.apk`（{1} 字节，约 {2} KB）  ' -f $tag, $sizeFmt, $kb)
    $bodyText += "`n" + ('**SHA-256**：`{0}`' -f $sha)
    if ($notesText) { $bodyText += "`n`n" + $notesText }
    [IO.File]::WriteAllText($bodyFile, $bodyText, (New-Object Text.UTF8Encoding($false)))

    & $pyCmd.Source $pyScript --tag $tag --body-file $bodyFile --asset $distApk --asset-name ("LocalMangaReader-{0}.apk" -f $tag) --target $headSha
    $pyRc = $LASTEXITCODE
    Remove-Item -LiteralPath $bodyFile -Force -ErrorAction SilentlyContinue
    if ($pyRc -ne 0) { Fail 'GitHub Release 发布失败' }
}

# ---------- 9. 汇总 ----------
Write-Host ''
Write-Host ''
Write-Host '================ 发布信息 ================'
Write-Host ('版本      : {0}（versionCode {1}）' -f $tag, $newCode)
Write-Host ('安装包    : {0}（{1} 字节，约 {2} KB）' -f $distApk, $sizeFmt, $kb)
Write-Host ('SHA-256   : {0}' -f $sha)
Write-Host ('dist 保留 : {0}' -f ($keptLabels -join '、'))
if ($olderLabels.Count -gt 0) { Write-Host ('仅 Release: {0}' -f ($olderLabels -join '、')) }
if ($Publish) {
    Write-Host 'GitHub    : 已推送 main 并创建/更新 Release'
} else {
    Write-Host '提示      : 本次仅本地准备；加 -Publish 可推送 main 并创建/更新 GitHub Release'
}
