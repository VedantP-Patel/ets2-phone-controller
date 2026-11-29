param(
    [string]$OverrideFile = "",
    [switch]$All,
    [switch]$WithVersions
)

$cands = [System.Collections.Generic.List[string]]::new()

function Add-Ets2Candidate([string]$RawPath) {
    if ([string]::IsNullOrWhiteSpace($RawPath)) { return }
    $p = $RawPath.Trim().Trim('"')
    if (-not $p) { return }
    if ($p -match 'eurotrucks2\.exe$') { $p = Split-Path -Parent $p }
    if (Test-Path (Join-Path $p 'bin\win_x64\eurotrucks2.exe')) {
        $cands.Add((Join-Path $p 'bin\win_x64'))
    } else {
        $cands.Add($p)
    }
}

# 1. Explicit user override(s) saved by start.bat [P] (supports multi-line for dual installs)
if (-not $OverrideFile) {
    $OverrideFile = Join-Path (Split-Path -Parent $PSScriptRoot) 'ets2_path.txt'
}
if (Test-Path $OverrideFile) {
    Get-Content $OverrideFile -ErrorAction SilentlyContinue | ForEach-Object {
        $line = $_.Trim()
        if ($line -and -not $line.StartsWith('#')) {
            Add-Ets2Candidate $line
        }
    }
}

# 2. Steam registry + libraryfolders.vdf
$steamPaths = [System.Collections.Generic.List[string]]::new()
$sp1 = (Get-ItemProperty -Path 'HKCU:\Software\Valve\Steam' -ErrorAction SilentlyContinue).SteamPath
$sp2 = (Get-ItemProperty -Path 'HKLM:\SOFTWARE\WOW6432Node\Valve\Steam' -ErrorAction SilentlyContinue).InstallPath
$sp3 = (Get-ItemProperty -Path 'HKLM:\SOFTWARE\Valve\Steam' -ErrorAction SilentlyContinue).InstallPath
foreach ($sp in @($sp1, $sp2, $sp3)) {
    if ($sp -and (Test-Path $sp)) { $steamPaths.Add(($sp -replace '/', '\')) }
}

foreach ($sp in ($steamPaths | Select-Object -Unique)) {
    $cands.Add((Join-Path $sp 'steamapps\common\Euro Truck Simulator 2\bin\win_x64'))
    $vdf = Join-Path $sp 'steamapps\libraryfolders.vdf'
    if (Test-Path $vdf) {
        Select-String -Path $vdf -Pattern '"path"\s+"([^"]+)"' -ErrorAction SilentlyContinue | ForEach-Object {
            $lib = $_.Matches[0].Groups[1].Value -replace '\\\\', '\'
            $cands.Add((Join-Path $lib 'steamapps\common\Euro Truck Simulator 2\bin\win_x64'))
        }
    }
}

# 3. Windows Uninstall registry entries (Steam, Retail, standalone installs)
$uninstRoots = @(
    'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*',
    'HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*',
    'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\*'
)
Get-ItemProperty $uninstRoots -ErrorAction SilentlyContinue |
    Where-Object { $_.DisplayName -like '*Euro Truck Simulator 2*' -and $_.InstallLocation } |
    ForEach-Object {
        Add-Ets2Candidate $_.InstallLocation
    }

# 4. Standard & common library paths + side-by-side folders (e.g. ETS2 1.57 / Euro Truck Simulator 2*)
$drives = [System.IO.DriveInfo]::GetDrives() |
    Where-Object { $_.DriveType -eq 'Fixed' -and $_.IsReady } |
    ForEach-Object { $_.RootDirectory.FullName.TrimEnd('\') }

foreach ($d in $drives) {
    $cands.Add("$d\Program Files (x86)\Steam\steamapps\common\Euro Truck Simulator 2\bin\win_x64")
    $cands.Add("$d\Program Files\Steam\steamapps\common\Euro Truck Simulator 2\bin\win_x64")
    $cands.Add("$d\SteamLibrary\steamapps\common\Euro Truck Simulator 2\bin\win_x64")
    $cands.Add("$d\Steam\steamapps\common\Euro Truck Simulator 2\bin\win_x64")
    foreach ($parent in @("$d\Games", "$d")) {
        if (Test-Path $parent) {
            Get-ChildItem -Path $parent -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -like 'Euro Truck Simulator 2*' -or $_.Name -like 'ETS2*' } |
                ForEach-Object { Add-Ets2Candidate $_.FullName }
        }
    }
}

$seen = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)
$foundList = [System.Collections.Generic.List[string]]::new()

foreach ($raw in $cands) {
    if (-not $raw) { continue }
    $exe = Join-Path $raw 'eurotrucks2.exe'
    if (Test-Path $exe) {
        try {
            $norm = [System.IO.Path]::GetFullPath($raw).TrimEnd('\')
            if ($seen.Add($norm)) {
                $foundList.Add($norm)
            }
        } catch {}
    }
}

$results = if ($All) { $foundList } else { $foundList | Select-Object -First 1 }
foreach ($dir in $results) {
    if ($WithVersions) {
        $ver = ''
        try {
            $vi = [System.Diagnostics.FileVersionInfo]::GetVersionInfo((Join-Path $dir 'eurotrucks2.exe'))
            $ver = if ($vi.ProductVersion) { $vi.ProductVersion.Trim() } elseif ($vi.FileVersion) { $vi.FileVersion.Trim() } else { '' }
        } catch {}
        if (-not $ver) { $ver = 'unknown' }
        Write-Output "$dir`t$ver"
    } else {
        Write-Output $dir
    }
}
