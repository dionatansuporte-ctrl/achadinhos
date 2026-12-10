# Robo das Ofertas - backup completo sem Node (2026-11-05). Mesmo formato dos backups antigos:
#   db.sql          -> banco inteiro (pg_dump com DROP/CREATE, pronto para restaurar)
#   config/api.env  -> credenciais e a TOKEN_ENCRYPTION_KEY (sem ela, nada salvo em Configuracoes abre)
#   wa-auth/        -> sessao do WhatsApp principal; wa-sessions/ -> os outros numeros (n2.., descartavel)
#   cache/          -> estado das importacoes e convites
#   source/         -> o codigo (sem ferramentas, builds, logs e backups)
# Uso: backup.ps1 [manual|auto]   -> gera backups\ofertasdahora-AAAAMMDDHHmm-<tipo>.zip
# Automaticos: ficam os dos ultimos 3 dias (o mais novo nunca e apagado). Manuais: os 15 mais novos; os dos
# ultimos 30 dias nunca sao apagados.
param([ValidateSet('manual', 'auto')][string]$Tipo = 'manual')
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$backups = Join-Path $root 'backups'
$api = Join-Path $root 'apps\api'
$KEEP = 15; $AUTO_KEEP_DAYS = 3

function Find-Pgsql {
  foreach ($d in @($env:PGSQL_DIR, (Join-Path $root '..\pgsql'), (Join-Path $root 'pgsql'))) {
    if ($d -and (Test-Path (Join-Path $d 'bin\pg_dump.exe'))) { return (Resolve-Path $d).Path }
  }
  throw 'Nao achei pgsql\bin\pg_dump.exe. Extraia o PostgreSQL em "C:\Criar sites\pgsql" ou defina PGSQL_DIR.'
}

New-Item -ItemType Directory -Force $backups | Out-Null
$agora = [DateTime]::UtcNow
$sp = [TimeZoneInfo]::ConvertTimeFromUtc($agora, [TimeZoneInfo]::FindSystemTimeZoneById('E. South America Standard Time'))
$nome = 'ofertasdahora-{0}-{1}.zip' -f $sp.ToString('yyyyMMddHHmm'), $Tipo
$zip = Join-Path $backups $nome
$staging = Join-Path $env:TEMP ('ofertasdahora-bkp-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
New-Item -ItemType Directory -Force $staging | Out-Null

try {
  # 1. banco
  $pgsql = Find-Pgsql
  $env:PGPASSWORD = (& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'db-senha.ps1') get).Trim()
  $db = Join-Path $staging 'db.sql'
  Write-Host '  Copiando o banco de dados...'
  cmd /c "`"$pgsql\bin\pg_dump.exe`" -h localhost -p 5432 -U postgres --clean --if-exists --no-owner achadinhopro > `"$db`" 2> `"$staging\pg_dump.err`""
  $dbBytes = if (Test-Path $db) { (Get-Item $db).Length } else { 0 }
  if ($LASTEXITCODE -ne 0 -or $dbBytes -lt 100) {
    $erro = if (Test-Path "$staging\pg_dump.err") { (Get-Content "$staging\pg_dump.err" -Raw) } else { '' }
    if (-not $erro) { $erro = 'o PostgreSQL esta ligado? (OfertasDaHora.bat, opcao Iniciar)' }
    throw "Falha no pg_dump: $($erro.Trim().Substring(0, [Math]::Min(300, $erro.Trim().Length)))"
  }
  Remove-Item "$staging\pg_dump.err" -Force -ErrorAction SilentlyContinue

  # 2. credenciais, sessoes do WhatsApp e cache
  function Copia($de, $para) {
    if (-not (Test-Path $de)) { return $false }
    New-Item -ItemType Directory -Force (Split-Path -Parent $para) | Out-Null
    Copy-Item $de $para -Recurse -Force
    return $true
  }
  Copia (Join-Path $api '.env') (Join-Path $staging 'config\api.env') | Out-Null
  Copia (Join-Path $root 'achadinho\.env') (Join-Path $staging 'config\achadinho.env') | Out-Null
  $wa = Copia (Join-Path $api '.wa-auth') (Join-Path $staging 'wa-auth')
  $extra = @(Get-ChildItem $api -Directory -Force -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^\.wa-auth-[a-z0-9]+$' -and $_.Name -notlike '*-encerrada' })
  foreach ($d in $extra) { Copia $d.FullName (Join-Path $staging ('wa-sessions\' + $d.Name)) | Out-Null }
  # Sessões do WhatsApp do sistema em Java (achadinho\dados\whatsapp: principal, n2.., descartavel).
  $dados = Join-Path $root 'achadinho\dados'
  if (Test-Path $dados) {
    & robocopy $dados (Join-Path $staging 'achadinho-dados') /E /R:2 /W:1 /NFL /NDL /NJH /NJS /NC /NS /NP /XD '*-encerrada' /XF '*.tmp' | Out-Null
  }
  if (Copia (Join-Path $api '.cache') (Join-Path $staging 'cache')) {
    Get-ChildItem (Join-Path $staging 'cache') -Filter '*.tmp' -ErrorAction SilentlyContinue | Remove-Item -Force
  }

  # 3. codigo (sem ferramentas, builds, logs, backups, sessoes e a senha do banco, que so abre neste PC)
  Write-Host '  Copiando o codigo...'
  $src = Join-Path $staging 'source'
  New-Item -ItemType Directory -Force $src | Out-Null
  & robocopy $root $src /E /R:2 /W:1 /NFL /NDL /NJH /NJS /NC /NS /NP `
    /XD node_modules dist logs backups .git '.wa-auth*' .cache generated ferramentas alvo pgsql dados `
    /XF '*.log' '*.zip' .db-secret .db-secret.novo | Out-Null
  if ($LASTEXITCODE -ge 8) { throw "Falha ao copiar o codigo (robocopy $LASTEXITCODE)." }

  # 4. manifesto e zip
  @{
    app = 'Robô de Ofertas 2.0'; createdAt = $agora.ToString('o'); kind = $Tipo; host = $env:COMPUTERNAME; dbBytes = $dbBytes
    whatsappSession = $wa; whatsappExtra = @($extra | ForEach-Object { $_.Name.Substring(9) }); engine = 'java'
    restore = 'Arraste este .zip sobre o OfertasDaHora.bat (na raiz do projeto) ou use a opcao Restaurar do menu. Em outra maquina: extraia source/ para uma pasta, coloque o Java 21 e o Maven em achadinho\ferramentas e faca o mesmo com o OfertasDaHora.bat de la.'
  } | ConvertTo-Json | Set-Content (Join-Path $staging 'manifest.json') -Encoding UTF8
  Write-Host '  Compactando...'
  # tar do Windows (bsdtar) gera .zip e le arquivos que o antivirus ainda esta inspecionando.
  $tar = Join-Path $env:SystemRoot 'System32\tar.exe'
  & $tar -a -c -f $zip -C $staging .
  if ($LASTEXITCODE -ne 0 -or -not (Test-Path $zip)) {
    Compress-Archive -Path "$staging\*" -DestinationPath $zip -CompressionLevel Optimal -Force
  }
} catch {
  # Zip pela metade nao pode ficar: contaria como "o automatico de hoje".
  Remove-Item $zip -Force -ErrorAction SilentlyContinue
  Remove-Item $staging -Recurse -Force -ErrorAction SilentlyContinue
  Write-Host "  FALHOU: $($_.Exception.Message)" -ForegroundColor Red
  exit 1
}
Remove-Item $staging -Recurse -Force -ErrorAction SilentlyContinue

# 5. limpeza dos antigos
$todos = Get-ChildItem $backups -Filter 'ofertasdahora-*.zip' | Where-Object { $_.Name -match '^ofertasdahora-\d{12}-(manual|auto)\.zip$' } | Sort-Object LastWriteTime -Descending
$autos = @($todos | Where-Object { $_.Name -like '*-auto.zip' })
for ($i = 1; $i -lt $autos.Count; $i++) {
  if ($i -ge $AUTO_KEEP_DAYS -or $autos[$i].LastWriteTime -lt (Get-Date).AddDays(-$AUTO_KEEP_DAYS)) { Remove-Item $autos[$i].FullName -Force -ErrorAction SilentlyContinue }
}
$manuais = @($todos | Where-Object { $_.Name -like '*-manual.zip' })
if ($manuais.Count -gt $KEEP) { $manuais | Select-Object -Skip $KEEP | Where-Object { $_.LastWriteTime -le (Get-Date).AddDays(-30) } | Remove-Item -Force -ErrorAction SilentlyContinue }

$mb = [Math]::Round((Get-Item $zip).Length / 1MB, 1)
Write-Host "  Pronto: backups\$nome ($mb MB)"
exit 0
