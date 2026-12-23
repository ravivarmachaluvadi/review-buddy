<#
.SYNOPSIS
  Downloads one public GitHub pull request into a local repo for a check on real code: `master` at the
  PR's target commit, `pr-<number>` (checked out) at its head.

.DESCRIPTION
  Fetches only the commits the check needs (the PR's commits plus their parents, and the target commit), not the
  project's whole history. Then proves the setup before anything is measured on it:
    - the local merge-base equals the one GitHub reports for the PR;
    - `git diff --stat master...pr-<number>` has as many files as GitHub's PR page.
  Needs git and a logged-in GitHub CLI (gh). Writes to %LOCALAPPDATA%\ReviewBuddy\eval\<Name>, outside OneDrive.

.EXAMPLE
  ./scripts/fetch-public-pr.ps1 -Repo apache/kafka -Number 24501 -Name kafka-24501
#>
param(
    [Parameter(Mandatory)] [string] $Repo,
    [Parameter(Mandatory)] [int] $Number,
    [Parameter(Mandatory)] [string] $Name
)
$ErrorActionPreference = 'Stop'

function Invoke-Git {
    git -C $dir @args
    if ($LASTEXITCODE -ne 0) { throw "git $args failed" }
}

$pr = gh api "repos/$Repo/pulls/$Number" | ConvertFrom-Json
if (-not $pr.merged) { Write-Warning "PR $Number is not merged" }
$compare = gh api "repos/$Repo/compare/$($pr.base.sha)...$($pr.head.sha)" | ConvertFrom-Json
$mergeBase = $compare.merge_base_commit.sha

$dir = Join-Path $env:LOCALAPPDATA "ReviewBuddy\eval\$Name"
if (-not (Test-Path (Join-Path $dir '.git'))) {
    New-Item -ItemType Directory -Force $dir | Out-Null
    Invoke-Git init -q -b master
    Invoke-Git config core.autocrlf false
    Invoke-Git remote add origin "https://github.com/$Repo.git"
}

# Deep enough that both sides reach the merge-base: every commit between the head and the merge-base is one of the
# PR's "ahead" commits, and every commit between the target and the merge-base is a "behind" one
Invoke-Git fetch -q --depth=$($compare.ahead_by + 1) origin $pr.head.sha
Invoke-Git fetch -q --depth=$($compare.behind_by + 1) origin $pr.base.sha
Invoke-Git branch -f master $pr.base.sha
Invoke-Git checkout -q -B "pr-$Number" $pr.head.sha

$localMergeBase = (git -C $dir merge-base master "pr-$Number").Trim()
if ($localMergeBase -ne $mergeBase) { throw "merge-base $localMergeBase differs from GitHub's $mergeBase" }
$stat = (git -C $dir diff --stat "master...pr-$Number" | Select-Object -Last 1).Trim()
$files = [int]($stat -replace ' files? changed.*', '')
if ($files -ne $pr.changed_files) { throw "git counts $files files, GitHub $($pr.changed_files)" }

[pscustomobject]@{
    Repo      = $Repo
    PR        = $Number
    Title     = $pr.title
    Folder    = $dir
    Branch    = "pr-$Number"
    MergeBase = $mergeBase.Substring(0, 10)
    GitStat   = $stat
    GitHub    = "$($pr.changed_files) files, +$($pr.additions) -$($pr.deletions)"
} | Format-List
