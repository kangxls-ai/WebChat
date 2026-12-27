$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
Push-Location frontend
try {
    & npm.cmd ci --legacy-peer-deps
    if ($LASTEXITCODE -ne 0) { throw '前端依赖安装失败' }
    & npm.cmd run build
    if ($LASTEXITCODE -ne 0) { throw '前端构建失败' }
} finally { Pop-Location }
& .\gradlew.bat clean test bootJar --no-daemon
if ($LASTEXITCODE -ne 0) { throw '服务端构建或测试失败' }
$chatDist = Join-Path $PSScriptRoot 'build/distribution/WebChat'
New-Item -ItemType Directory -Force (Join-Path $chatDist 'config') | Out-Null
Copy-Item -LiteralPath 'build/libs/WebChat.jar' -Destination $chatDist
Copy-Item -LiteralPath 'start.ps1','start.cmd','start.sh','README.md','VALIDATION.md' -Destination $chatDist
Copy-Item -LiteralPath 'config/application.example.yml' -Destination (Join-Path $chatDist 'config')
Compress-Archive -Path "$chatDist/*" -DestinationPath 'build/WebChat-1.0.1.zip' -Force
Write-Host '发布包：build/WebChat-1.0.1.zip'
