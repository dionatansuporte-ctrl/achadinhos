# Robo das Ofertas - prepara um computador novo para rodar o sistema (sem Node, sem instalar nada no Windows).
# Pode rodar quantas vezes quiser: so faz o que estiver faltando.
#   1. Java 25 e Maven portateis em achadinho\ferramentas (baixa e confere a assinatura)
#   2. PostgreSQL portatil em ..\pgsql (ao lado da pasta do projeto), cria o banco e a senha (DPAPI)
#   3. Tabelas do banco (migracoes em apps\api\prisma\migrations), se o banco estiver vazio
#   4. Arquivo .env com chaves novas, se nao existir
#   5. Compila o programa (achadinho\alvo\achadinho.jar)
# Depois, para trazer os dados de outra maquina: OfertasDaHora.bat > Restaurar um backup.
$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = 'Tls12'
$root = Split-Path -Parent $PSScriptRoot
$app = Join-Path $root 'achadinho'
$ferr = Join-Path $app 'ferramentas'
$tar = Join-Path $env:SystemRoot 'System32\tar.exe'
$pgsql = if ($env:PGSQL_DIR) { $env:PGSQL_DIR } else { [IO.Path]::GetFullPath((Join-Path $root '..\pgsql')) }

function Passo($t) { Write-Host ''; Write-Host "==> $t" -ForegroundColor Cyan }
function Baixa($url, $destino) {
  Write-Host "    baixando $url"
  Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $destino
}
# Extrai direto no destino com o tar do Windows: o antivirus trava DLLs quando se extrai no Temp e move depois.
function Extrai($zip, $destino) {
  New-Item -ItemType Directory -Force $destino | Out-Null
  & $tar -xf $zip -C $destino --strip-components=1
  if ($LASTEXITCODE -ne 0) { throw "Falha ao extrair $zip" }
}

Write-Host '================================================================'
Write-Host '  Robo das Ofertas - configurar este computador'
Write-Host '================================================================'
Write-Host "  Projeto:    $root"
Write-Host "  PostgreSQL: $pgsql"

# ---------- 1. Java 25 + Maven ----------
Passo 'Java 25'
$java = Join-Path $ferr 'jdk25\bin\java.exe'
if (Test-Path $java) { Write-Host '    ja existe.' } else {
  $info = Invoke-RestMethod 'https://api.adoptium.net/v3/assets/latest/25/hotspot?architecture=x64&image_type=jdk&os=windows&vendor=eclipse'
  $pkg = $info[0].binary.package
  $zip = Join-Path $env:TEMP 'achadinho-jdk25.zip'
  Baixa $pkg.link $zip
  if ((Get-FileHash $zip -Algorithm SHA256).Hash.ToLower() -ne $pkg.checksum) { throw 'A assinatura do Java baixado nao confere. Tente de novo.' }
  Extrai $zip (Join-Path $ferr 'jdk25'); Remove-Item $zip -Force
  Write-Host "    instalado: $($info[0].release_name)"
}
Passo 'Maven'
$mvn = Join-Path $ferr 'maven\bin\mvn.cmd'
if (Test-Path $mvn) { Write-Host '    ja existe.' } else {
  $v = '3.9.9'
  $zip = Join-Path $env:TEMP 'achadinho-maven.zip'
  Baixa "https://archive.apache.org/dist/maven/maven-3/$v/binaries/apache-maven-$v-bin.zip" $zip
  $esperado = ((Invoke-WebRequest -UseBasicParsing "https://archive.apache.org/dist/maven/maven-3/$v/binaries/apache-maven-$v-bin.zip.sha512").Content -split '\s')[0].Trim().ToLower()
  if ((Get-FileHash $zip -Algorithm SHA512).Hash.ToLower() -ne $esperado) { throw 'A assinatura do Maven baixado nao confere. Tente de novo.' }
  Extrai $zip (Join-Path $ferr 'maven'); Remove-Item $zip -Force
  Write-Host "    instalado: Maven $v"
}

# ---------- 2. PostgreSQL portatil ----------
Passo 'PostgreSQL'
if (Test-Path (Join-Path $pgsql 'bin\pg_ctl.exe')) { Write-Host '    ja existe.' } else {
  # Binarios zip da EDB (sem instalador). Tenta as versoes mais novas do 18 ate achar uma publicada.
  $zip = Join-Path $env:TEMP 'achadinho-pgsql.zip'; $ok = $false
  foreach ($minor in 12..0) {
    $url = "https://get.enterprisedb.com/postgresql/postgresql-18.$minor-1-windows-x64-binaries.zip"
    try { Invoke-WebRequest -UseBasicParsing -Method Head -Uri $url -TimeoutSec 20 | Out-Null } catch { continue }
    Baixa $url $zip; $ok = $true; break
  }
  if (-not $ok) { throw 'Nao achei o zip do PostgreSQL 18 para baixar. Baixe "Windows x86-64 binaries" em https://www.enterprisedb.com/download-postgresql-binaries e extraia em ' + $pgsql }
  Extrai $zip $pgsql; Remove-Item $zip -Force
  Write-Host "    instalado em $pgsql"
}
Write-Host '    ligando o banco (na primeira vez cria o banco e a senha)...'
$env:PGSQL_DIR = $pgsql
cmd /c "`"$PSScriptRoot\postgres.bat`" start"
if ($LASTEXITCODE -ne 0) { throw 'O PostgreSQL nao subiu. Veja logs\postgres.log.' }

# ---------- 3. Tabelas ----------
Passo 'Tabelas do banco'
$env:PGPASSWORD = (& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'db-senha.ps1') get).Trim()
$psql = Join-Path $pgsql 'bin\psql.exe'
$temUser = (& $psql -h localhost -U postgres -d achadinhopro -Atq -c "SELECT 1 FROM information_schema.tables WHERE table_name='User'").Trim()
if ($temUser -eq '1') { Write-Host '    ja existem.' } else {
  $migs = Get-ChildItem (Join-Path $root 'apps\api\prisma\migrations') -Directory | Sort-Object Name
  foreach ($m in $migs) {
    $sql = Join-Path $m.FullName 'migration.sql'
    if (-not (Test-Path $sql)) { continue }
    & $psql -h localhost -U postgres -d achadinhopro -q -v ON_ERROR_STOP=1 -f $sql | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Falha ao criar as tabelas ($($m.Name))." }
  }
  Write-Host "    criadas ($($migs.Count) migracoes). O primeiro cadastro no painel vira o administrador."
}

# ---------- 4. .env ----------
Passo 'Configuracao (.env)'
$envFile = Join-Path $root 'apps\api\.env'
if (Test-Path $envFile) { Write-Host '    ja existe.' } else {
  $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
  $b = New-Object byte[] 48; $rng.GetBytes($b); $jwt = [Convert]::ToBase64String($b)
  $k = New-Object byte[] 32; $rng.GetBytes($k); $tok = [Convert]::ToBase64String($k)
  $exemplo = Join-Path $root 'apps\api\.env.example'
  $texto = if (Test-Path $exemplo) { Get-Content $exemplo -Raw } else { "DATABASE_URL=postgresql://postgres@localhost:5432/achadinhopro`nWEB_URL=http://127.0.0.1:3333`nJWT_SECRET=`nTOKEN_ENCRYPTION_KEY=`n" }
  $texto = $texto -replace '(?m)^JWT_SECRET=.*$', "JWT_SECRET=$jwt" -replace '(?m)^TOKEN_ENCRYPTION_KEY=.*$', "TOKEN_ENCRYPTION_KEY=$tok" -replace '(?m)^WEB_URL=.*$', 'WEB_URL=http://127.0.0.1:3333'
  New-Item -ItemType Directory -Force (Split-Path -Parent $envFile) | Out-Null
  [IO.File]::WriteAllText($envFile, $texto, (New-Object Text.UTF8Encoding $false))
  Write-Host '    criado com chaves novas. As credenciais das lojas se preenchem no painel, em Configuracoes.'
  Write-Host '    (Se for restaurar um backup, o .env do backup substitui este.)'
}

# ---------- 5. Compilar ----------
Passo 'Compilando o programa'
cmd /c "`"$app\compilar.bat`""
if ($LASTEXITCODE -ne 0) { throw 'Falha ao compilar.' }

Write-Host ''
Write-Host '================================================================' -ForegroundColor Green
Write-Host '  Computador configurado!' -ForegroundColor Green
Write-Host '  - Para trazer os dados de outra maquina: OfertasDaHora.bat > 4 Restaurar um backup'
Write-Host '  - Para ligar: OfertasDaHora.bat > 1 Iniciar   (painel em http://127.0.0.1:3333)'
Write-Host '  - Para subir sozinho ao ligar o PC: OfertasDaHora.bat > 6'
Write-Host '================================================================' -ForegroundColor Green
exit 0
