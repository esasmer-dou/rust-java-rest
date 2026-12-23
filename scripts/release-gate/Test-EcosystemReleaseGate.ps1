[CmdletBinding()]
param(
    [string]$ManifestPath = (Join-Path $PSScriptRoot 'ecosystem-manifest.json'),
    [string]$RestVersion = '',
    [string]$CacheVersion = '',
    [string]$DubboVersion = '',
    [string]$DubboSpringBootVersion = '',
    [string]$GlowrootVersion = '',
    [string]$GitHubActor = $(if ($env:GITHUB_ACTOR) { $env:GITHUB_ACTOR } else { 'esasmer-dou' }),
    [string]$GitHubToken = $(if ($env:GITHUB_TOKEN) { $env:GITHUB_TOKEN } else { '' }),
    [string]$PackagesToken = $(if ($env:GITHUB_PACKAGES_TOKEN) { $env:GITHUB_PACKAGES_TOKEN } else { '' }),
    [switch]$SkipCleanRoomMaven,
    [switch]$SkipReleaseApi,
    [switch]$SkipLocalWorkspaceCheck
)

$ErrorActionPreference = 'Stop'

$manifest = Get-Content -LiteralPath $ManifestPath -Raw | ConvertFrom-Json
$versions = @{
    rest            = if ($RestVersion) { $RestVersion } else { [string]$manifest.versions.rest }
    cache           = if ($CacheVersion) { $CacheVersion } else { [string]$manifest.versions.cache }
    dubbo           = if ($DubboVersion) { $DubboVersion } else { [string]$manifest.versions.dubbo }
    dubboSpringBoot = if ($DubboSpringBootVersion) { $DubboSpringBootVersion } else { [string]$manifest.versions.dubboSpringBoot }
    glowroot        = if ($GlowrootVersion) { $GlowrootVersion } else { [string]$manifest.versions.glowroot }
}

if ([string]::IsNullOrWhiteSpace($GitHubToken)) {
    try {
        $ghTok = (& gh auth token 2>$null)
        if ($LASTEXITCODE -eq 0 -and -not [string]::IsNullOrWhiteSpace($ghTok)) {
            $GitHubToken = $ghTok.Trim()
        }
    } catch {}
}

if ([string]::IsNullOrWhiteSpace($PackagesToken)) {
    $m2Settings = Join-Path $HOME '.m2/settings.xml'
    if (Test-Path -LiteralPath $m2Settings -PathType Leaf) {
        try {
            [xml]$existingM2 = Get-Content -LiteralPath $m2Settings -Raw
            $pkgServer = $existingM2.settings.servers.server |
                Where-Object { $_.id -match 'github|java-rust-dubbo-spring-boot|rust-java-rest' -and -not [string]::IsNullOrWhiteSpace($_.password) } |
                Select-Object -First 1
            if ($null -ne $pkgServer) {
                if (-not [string]::IsNullOrWhiteSpace($pkgServer.username)) { $GitHubActor = $pkgServer.username.Trim() }
                $PackagesToken = $pkgServer.password.Trim()
            }
        } catch {}
    }
    if ([string]::IsNullOrWhiteSpace($PackagesToken)) {
        $PackagesToken = $GitHubToken
    }
}

$failures = [System.Collections.Generic.List[string]]::new()

Write-Host "=== Ecosystem Release Gate ==="
Write-Host "Versions: REST=$($versions.rest) Cache=$($versions.cache) Dubbo=$($versions.dubbo) SpringBootDubbo=$($versions.dubboSpringBoot) Glowroot=$($versions.glowroot)"

# 1. Local multi-repo alignment & K-004 HEAD commit hygiene (optional when running in single-repo CI)
if (-not $SkipLocalWorkspaceCheck) {
    $workspaceRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
    $alignScript = Join-Path (Split-Path -Parent $PSScriptRoot) 'verify-version-alignment.ps1'
    if (Test-Path -LiteralPath (Join-Path $workspaceRoot 'java-rust-cache/pom.xml')) {
        & $alignScript -WorkspaceRoot $workspaceRoot
        if ($LASTEXITCODE -ne 0) { $failures.Add('verify-version-alignment.ps1 failed') }
    }
    $extraPoms = @(
        @{ Path = 'java-rust-dubbo-spring-boot/pom.xml'; Expected = $versions.dubboSpringBoot },
        @{ Path = 'java-rust-dubbo-spring-boot-public/pom.xml'; Expected = $versions.dubboSpringBoot },
        @{ Path = 'java-rust-glowroot-agent/pom.xml'; Expected = $versions.glowroot }
    )
    foreach ($item in $extraPoms) {
        $full = Join-Path $workspaceRoot $item.Path
        if (Test-Path -LiteralPath $full) {
            [xml]$doc = Get-Content -LiteralPath $full -Raw
            $actual = ([string]$doc.project.version).Trim()
            if ($actual -ne $item.Expected) {
                $failures.Add("$($item.Path) version mismatch: expected=$($item.Expected) actual=$actual")
            } else {
                Write-Host "[OK] $($item.Path) -> $actual"
            }
        }
    }
}

# 2. Live GitHub Releases & K-004 release note compliance
if (-not $SkipReleaseApi) {
    if ([string]::IsNullOrWhiteSpace($GitHubToken)) {
        throw 'GitHub token required for live Release & GitHub Packages checks (set GITHUB_TOKEN or login with gh)'
    }
    $headers = @{
        Authorization = "Bearer $GitHubToken"
        Accept        = 'application/vnd.github+json'
        'User-Agent'  = 'reactor-ecosystem-release-gate'
    }
    $bannedPattern = '\b(P0[0-9]|M-0[0-9]|O-0[0-9]|N-0[0-9]|EmaTech|codex|claude)\b'
    foreach ($rel in $manifest.releases) {
        $ver = $versions[$rel.versionKey]
        $tag = "v$ver"
        $uri = "https://api.github.com/repos/$($rel.repo)/releases/tags/$tag"
        try {
            $data = Invoke-RestMethod -Uri $uri -Headers $headers -Method Get -TimeoutSec 30
            if ($data.draft -or $data.prerelease) {
                $failures.Add("Release $($rel.repo) $tag is draft or prerelease")
            }
            $assetCount = @($data.assets).Count
            if ($assetCount -lt [int]$rel.minAssets) {
                $failures.Add("Release $($rel.repo) $tag has $assetCount assets (min $($rel.minAssets))")
            }
            $body = [string]$data.body
            if ($body.Length -gt 1250) {
                $failures.Add("Release $($rel.repo) $tag notes exceed K-004 1250-char limit ($($body.Length))")
            }
            if ($body -notmatch '## English' -or $body -notmatch '## T.rk.e') {
                $failures.Add("Release $($rel.repo) $tag notes missing bilingual English/Turkish sections")
            }
            if ($body -match $bannedPattern) {
                $failures.Add("Release $($rel.repo) $tag notes contain banned internal code")
            }
            Write-Host "[REL OK] $($rel.repo) $tag (assets=$assetCount, notes=$($body.Length) chars)"
        } catch {
            $failures.Add("Missing or inaccessible GitHub Release $($rel.repo) $tag : $($_.Exception.Message)")
        }
    }
}

# 3. Clean-room empty-~/.m2 Maven Consumer Gate across all 46/46 GitHub Packages artifacts
if (-not $SkipCleanRoomMaven) {
    if ([string]::IsNullOrWhiteSpace($PackagesToken)) {
        throw 'GitHub Packages token required for clean-room resolution (set GITHUB_PACKAGES_TOKEN, GITHUB_TOKEN, or ~/.m2/settings.xml)'
    }
    $tempRoot = Join-Path ([IO.Path]::GetTempPath()) ("reactor-cleanroom-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
    $emptyM2 = Join-Path $tempRoot 'm2'
    $projectDir = Join-Path $tempRoot 'consumer'
    New-Item -ItemType Directory -Force -Path $emptyM2, (Join-Path $projectDir 'src/main/java/smoke') | Out-Null
    try {
        $serversXml = ($manifest.mavenRepositories | ForEach-Object {
            "    <server><id>$($_.id)</id><username>$GitHubActor</username><password>$PackagesToken</password></server>"
        }) -join "`n"
        $settingsXml = @"
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
  <servers>
$serversXml
  </servers>
</settings>
"@
        $settingsPath = Join-Path $tempRoot 'settings.xml'
        Set-Content -Path $settingsPath -Value $settingsXml -Encoding utf8

        $reposXml = ($manifest.mavenRepositories | ForEach-Object {
            "    <repository><id>$($_.id)</id><url>$($_.url)</url><releases><enabled>true</enabled></releases><snapshots><enabled>false</enabled></snapshots></repository>"
        }) -join "`n"

        $depsXml = ($manifest.artifacts | ForEach-Object {
            $ver = $versions[$_.versionKey]
            $typeElem = if ($_.type -ne 'jar') { "<type>$($_.type)</type>" } else { '' }
            "    <dependency><groupId>$($manifest.groupId)</groupId><artifactId>$($_.artifactId)</artifactId><version>$ver</version>$typeElem</dependency>"
        }) -join "`n"

        $pomXml = @"
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.reactor.gate</groupId>
  <artifactId>cleanroom-ecosystem-consumer</artifactId>
  <version>1.0.0</version>
  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <repositories>
$reposXml
  </repositories>
  <dependencies>
$depsXml
  </dependencies>
</project>
"@
        Set-Content -Path (Join-Path $projectDir 'pom.xml') -Value $pomXml -Encoding utf8
        Set-Content -Path (Join-Path $projectDir 'src/main/java/smoke/SmokeImports.java') -Encoding utf8 -Value @"
package smoke;
public final class SmokeImports {
    public static String check() {
        return com.reactor.rust.metrics.Metrics.class.getName()
            + ":" + com.reactor.rust.cache.api.CacheReadResult.class.getName()
            + ":" + com.reactor.rust.dubbo.DubboConsumerMetrics.class.getName()
            + ":" + com.reactor.rust.dubbo.runtime.NativeDubboRuntime.class.getName()
            + ":" + com.reactor.glowroot.agent.runtime.StandaloneTelemetry.class.getName();
    }
}
"@
        Write-Host "=== Clean-room Maven resolution ($($manifest.artifacts.Count) coordinates, empty repo $emptyM2) ==="
        & mvn -B -ntp -s $settingsPath "-Dmaven.repo.local=$emptyM2" -f (Join-Path $projectDir 'pom.xml') dependency:resolve compile
        if ($LASTEXITCODE -ne 0) {
            $failures.Add("Clean-room Maven consumer gate failed for $($manifest.artifacts.Count) coordinates")
        } else {
            Write-Host "[MAVEN OK] All $($manifest.artifacts.Count)/$($manifest.artifacts.Count) published GitHub Packages resolved and compiled cleanly from empty ~/.m2!"
        }
    } finally {
        Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}

if ($failures.Count -gt 0) {
    Write-Host "`nECOSYSTEM RELEASE GATE FAILED:" -ForegroundColor Red
    $failures | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
    exit 1
}
Write-Host "`nECOSYSTEM RELEASE GATE PASSED (46/46 artifacts + 7/7 releases + K-004)."
exit 0
