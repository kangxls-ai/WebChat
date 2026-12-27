$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
if (!(Test-Path -LiteralPath './config/application.yml') -and !$env:CHAT_ADMIN_PASSWORD) {
    Copy-Item -LiteralPath './config/application.example.yml' -Destination './config/application.yml'
    Write-Host '已生成 config/application.yml。请修改管理员密码后重新启动。' -ForegroundColor Yellow
    exit 1
}
if (!(Get-Command java -ErrorAction SilentlyContinue)) { throw '请安装 Java 21，并将 java 加入 PATH。' }
& java '-Xms128m' '-Xmx768m' '-jar' './WebChat.jar'
exit $LASTEXITCODE
