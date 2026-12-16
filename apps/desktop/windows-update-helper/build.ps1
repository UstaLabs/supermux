# #172: build supermux-update.exe (the signed, elevated half of the Windows in-app update) with the .NET Framework's
# own C# compiler, present on every Windows (no SDK, no NuGet), then check it the way the app runs it: a swapped MSI
# is refused ("changed") and nothing is installed. Usage: build.ps1 -Out <path\supermux-update.exe> [-Version x.y.z]
param([Parameter(Mandatory = $true)][string]$Out, [string]$Version = "0.0.0")
$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$csc = Join-Path $env:SystemRoot "Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if (-not (Test-Path $csc)) { throw "no .NET Framework csc at $csc" }
$v = if ($Version -match '^(\d+)\.(\d+)\.(\d+)') { "$($Matches[1]).$($Matches[2]).$($Matches[3]).0" } else { "0.0.0.0" }
$info = Join-Path $env:TEMP "supermux-update-version.cs"
"[assembly: System.Reflection.AssemblyVersion(`"$v`")] [assembly: System.Reflection.AssemblyFileVersion(`"$v`")]" | Set-Content -Encoding UTF8 $info
New-Item -ItemType Directory -Force (Split-Path -Parent $Out) | Out-Null
& $csc /nologo /optimize+ /target:winexe /platform:anycpu "/win32manifest:$here\app.manifest" "/out:$Out" "$here\SupermuxUpdate.cs" $info
if ($LASTEXITCODE -ne 0) { throw "csc failed ($LASTEXITCODE)" }
$desc = (Get-Item $Out).VersionInfo.FileDescription
if ($desc -ne "supermux updater") { throw "FileDescription is '$desc', the UAC prompt would not say supermux updater" }

# Self-check (the runner is an elevated admin, so requireAdministrator starts it without a prompt): a wrong sha256
# must answer "changed" and run no msiexec.
function B64([string]$s) { if ($s -eq "") { "-" } else { [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($s)) } }
$dir = Join-Path $env:TEMP ("supermux-update-check-" + [guid]::NewGuid())
New-Item -ItemType Directory -Force $dir | Out-Null
$msi = Join-Path $dir "x.msi"; Set-Content $msi "not an msi"
$result = Join-Path $dir "install-result.txt"
$argv = @((B64 $msi), (B64 ("0" * 64)), (B64 "/i nothing /passive"), (B64 ""), (B64 "1"), (B64 $result)) -join " "
$p = Start-Process -FilePath $Out -ArgumentList $argv -Wait -PassThru
$answer = if (Test-Path $result) { (Get-Content $result -Raw).Trim() } else { "<none>" }
Remove-Item -Recurse -Force $dir
if ($answer -ne "changed") { throw "self-check: a swapped MSI answered '$answer' (exit $($p.ExitCode)), not 'changed'" }
Write-Host "supermux-update.exe built ($v, '$desc') and refused a swapped MSI"
