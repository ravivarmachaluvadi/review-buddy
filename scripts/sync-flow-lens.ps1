<#
.SYNOPSIS
Copies Flow Lens from personal-apps into the plugin: src/main/resources/web/flow-lens.html.

.DESCRIPTION
Runs personal-apps' tools/standalone-flow-lens.py, which writes Flow Lens as one self-contained file (Mermaid inside,
no network request), and saves it here with a header line naming the personal-apps commit it came from. The copy is
committed in this repo, so the plugin builds without personal-apps on disk.

It refuses while Flow Lens has uncommitted changes in personal-apps, so the header always names a commit that holds
exactly this Flow Lens. -AllowUncommitted copies anyway to try a change out; the header then says so, and
FlowLensResourceTest fails until it is copied again from a commit.

.EXAMPLE
./scripts/sync-flow-lens.ps1
./scripts/sync-flow-lens.ps1 -PersonalApps D:\code\personal-apps
#>
param(
    [string]$PersonalApps = (Join-Path $PSScriptRoot '..\..\personal-apps'),
    [switch]$AllowUncommitted
)
$ErrorActionPreference = 'Stop'

$repo = (Resolve-Path $PersonalApps).Path
$dirty = git -C $repo status --porcelain -- site/flow-lens.html tools/standalone-flow-lens.py docs/vendor
if ($LASTEXITCODE -ne 0) { throw "git status failed in $repo" }
if ($dirty -and -not $AllowUncommitted) {
    throw "personal-apps has uncommitted Flow Lens changes:`n$($dirty -join "`n")`nCommit them first, or pass -AllowUncommitted to try a change out."
}
$commit = (git -C $repo rev-parse HEAD).Trim()
if ($dirty) { $commit = "$commit plus uncommitted changes" }

$tmp = Join-Path ([IO.Path]::GetTempPath()) ("flow-lens-" + [guid]::NewGuid() + '.html')
try {
    python -I (Join-Path $repo 'tools\standalone-flow-lens.py') $tmp
    if ($LASTEXITCODE -ne 0) { throw 'standalone-flow-lens.py failed' }
    $utf8 = [Text.UTF8Encoding]::new($false)
    $html = [IO.File]::ReadAllText($tmp, $utf8)
} finally {
    Remove-Item $tmp -ErrorAction SilentlyContinue
}

$doctype = "<!doctype html>`n"
if (-not $html.StartsWith($doctype)) { throw 'the standalone file no longer starts with <!doctype html> on a line of its own' }
$header = "<!-- Flow Lens from personal-apps commit $commit, written by scripts/sync-flow-lens.ps1 on $(Get-Date -Format 'yyyy-MM-dd'). Don't edit it here. -->"
$out = Join-Path $PSScriptRoot '..\src\main\resources\web\flow-lens.html'
New-Item -ItemType Directory -Force (Split-Path $out) | Out-Null
[IO.File]::WriteAllText($out, $doctype + $header + "`n" + $html.Substring($doctype.Length), $utf8)
'wrote {0} ({1:N1} MB) from personal-apps {2}' -f (Resolve-Path $out).Path, ((Get-Item $out).Length / 1MB), $commit
