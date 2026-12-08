. "$PSScriptRoot\_common.ps1"

$userName = if ($env:GITEA_STUDENT_USER) { $env:GITEA_STUDENT_USER } else { 'student' }
$userPass = if ($env:GITEA_STUDENT_PASSWORD) { $env:GITEA_STUDENT_PASSWORD } else { 'student' }
$gitopsUrl = "http://${userName}:${userPass}@127.0.0.1:3001/${userName}/capstone-gitops.git"

$tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("gearrent-gitops-" + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null

try {
  Write-Host "== Syncing gitops/ to local Gitea capstone-gitops =="
  $repoDir = Join-Path $tmpDir 'gitops'
  git clone $gitopsUrl $repoDir
  if ($LASTEXITCODE -ne 0) { throw "Failed to clone capstone-gitops." }

  $overlayFile = Join-Path $repoDir 'overlays\dev\kustomization.yaml'
  $liveTag = $null
  if (Test-Path $overlayFile) {
    foreach ($line in Get-Content $overlayFile) {
      if ($line -match '^\s*newTag:\s*(\S+)') {
        $liveTag = $matches[1]
        break
      }
    }
  }

  Remove-Item -Recurse -Force (Join-Path $repoDir 'base') -ErrorAction SilentlyContinue
  Remove-Item -Recurse -Force (Join-Path $repoDir 'overlays') -ErrorAction SilentlyContinue
  Remove-Item -Force (Join-Path $repoDir 'README.md') -ErrorAction SilentlyContinue

  Copy-Item -Recurse -Force (Join-Path $RootDir 'gitops\base') (Join-Path $repoDir 'base')
  Copy-Item -Recurse -Force (Join-Path $RootDir 'gitops\overlays') (Join-Path $repoDir 'overlays')
  $readmeSrc = Join-Path $RootDir 'gitops\README.md'
  if (Test-Path $readmeSrc) { Copy-Item -Force $readmeSrc (Join-Path $repoDir 'README.md') }

  if ($liveTag -and $liveTag -ne 'initial') {
    $content = Get-Content $overlayFile -Raw
    $content = [regex]::Replace($content, 'newTag:\s*\S+', "newTag: $liveTag")
    Set-Content -Path $overlayFile -Value $content -NoNewline
    Write-Host "Preserved live image tag: $liveTag"
  }

  Push-Location $repoDir
  try {
    git config user.name 'Capstone Sync'
    git config user.email 'capstone-sync@example.local'
    git add -A
    git diff --cached --quiet
    if ($LASTEXITCODE -eq 0) {
      Write-Host "capstone-gitops is already up to date."
    } else {
      git commit -m "sync: update gitops manifests from monorepo"
      git push origin main
      if ($LASTEXITCODE -ne 0) { throw "Failed to push to capstone-gitops." }
      Write-Host "Pushed updated manifests to Gitea capstone-gitops."
    }
  } finally {
    Pop-Location
  }
  Write-Host "Cek status Argo CD di: https://127.0.0.1:8082"
} finally {
  Remove-Item -Recurse -Force $tmpDir -ErrorAction SilentlyContinue
}
