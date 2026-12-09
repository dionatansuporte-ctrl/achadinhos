# Robo das Ofertas - prepara um computador novo para rodar o sistema (sem Node, sem instalar nada no Windows).
# Pode rodar quantas vezes quiser: so faz o que estiver faltando.
#   1. Java 25 e Maven portateis em achadinho\ferramentas (baixa e confere a assinatura)
#   2. PostgreSQL portatil em ..\pgsql (ao lado da pasta do projeto), cria o banco e a senha (DPAPI)
#   3. Tabelas do banco (migracoes em apps\api\prisma\migrations), se o banco estiver vazio
#   4. Arquivo .env com chaves novas, se nao existir
#   5. Compila o programa (achadinho\alvo\achadinho.jar)
# Depois, para trazer os dados de outra maquina: OfertasDaHora.bat > Restaurar um backup.
#
# -Completo (2026-12-09, pedido do usuario: "migrar para outra maquina e so rodar o bat"): e o que o
# OfertasDaHora.bat roda sozinho quando falta alguma coisa. Alem do acima, instala o runtime do Visual C++
# (o PostgreSQL precisa), conserta a senha de um banco copiado de outro PC, oferece restaurar o backup mais
# novo, liga o inicio automatico, sobe o sistema e abre o painel.
param([switch]$Completo)
$ErrorActionPreference = 'Stop'
trap {
  Write-Host ''
  Write-Host "  ERRO: $($_.Exception.Message)" -ForegroundColor Red
  Write-Host '  Corrija (internet, permissao, porta...) e rode o OfertasDaHora.bat de novo: ele refaz so o que faltou.' -ForegroundColor Yellow
  exit 1
}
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

# Rodando de novo com o sistema no ar, a compilacao do passo 5 estragaria o programa em uso: para antes.
$rodando = Get-CimInstance Win32_Process -Filter "Name='java.exe' or Name='javaw.exe'" | Where-Object { $_.CommandLine -like '*achadinho.jar*' }
if ($rodando) {
  Passo 'Parando o sistema (ele sobe de novo no fim)'
  cmd /c "`"$PSScriptRoot\parar.bat`"" | Out-Null
  Start-Sleep -Seconds 3
}

# Pasta baixada da internet (zip do GitHub, pendrive...): o Windows marca os scripts e pode bloquear.
Get-ChildItem -Path $root -File -Include *.bat, *.ps1, *.cmd -ErrorAction SilentlyContinue | Unblock-File -ErrorAction SilentlyContinue
foreach ($d in @($PSScriptRoot, $app)) { Get-ChildItem -Path $d -File -ErrorAction SilentlyContinue | Unblock-File -ErrorAction SilentlyContinue }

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
# O PostgreSQL da EDB precisa do runtime do Visual C++ 2015-2022, que um Windows recem-instalado pode nao ter.
Passo 'Runtime do Visual C++ (usado pelo PostgreSQL)'
$sys = Join-Path $env:SystemRoot 'System32'
if ((Test-Path (Join-Path $sys 'vcruntime140.dll')) -and (Test-Path (Join-Path $sys 'vcruntime140_1.dll')) -and (Test-Path (Join-Path $sys 'msvcp140.dll'))) { Write-Host '    ja existe.' } else {
  $exe = Join-Path $env:TEMP 'achadinho-vc_redist.x64.exe'
  Baixa 'https://aka.ms/vs/17/release/vc_redist.x64.exe' $exe
  $assin = Get-AuthenticodeSignature $exe
  if ($assin.Status -ne 'Valid' -or $assin.SignerCertificate.Subject -notmatch 'O=Microsoft Corporation') { Remove-Item $exe -Force; throw 'A assinatura do runtime do Visual C++ baixado nao confere. Tente de novo.' }
  Write-Host '    instalando (o Windows vai pedir permissao de administrador: clique em Sim)...'
  $p = Start-Process -FilePath $exe -ArgumentList '/install', '/quiet', '/norestart' -Verb RunAs -Wait -PassThru
  Remove-Item $exe -Force -ErrorAction SilentlyContinue
  # 0 = instalado, 1638 = ja tinha versao igual/mais nova, 3010 = instalado, pede reiniciar (funciona assim mesmo)
  if (@(0, 1638, 3010) -notcontains $p.ExitCode) { throw "O runtime do Visual C++ nao instalou (codigo $($p.ExitCode)). Instale a mao: https://aka.ms/vs/17/release/vc_redist.x64.exe" }
  Write-Host '    instalado.'
}

# Outro PostgreSQL (instalado no Windows) ocupando a porta 5432 impede o nosso de subir.
$porta = Get-NetTCPConnection -LocalPort 5432 -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
if ($porta) {
  $dono = Get-CimInstance Win32_Process -Filter "ProcessId=$($porta.OwningProcess)" -ErrorAction SilentlyContinue
  if ($dono -and $dono.ExecutablePath -and -not $dono.ExecutablePath.StartsWith($pgsql, [StringComparison]::OrdinalIgnoreCase)) {
    throw "A porta 5432 esta ocupada por outro programa ($($dono.ExecutablePath)). Provavelmente um PostgreSQL instalado no Windows: pare o servico dele (services.msc) e rode de novo."
  }
}

Write-Host '    ligando o banco (na primeira vez cria o banco e a senha)...'
$env:PGSQL_DIR = $pgsql
cmd /c "`"$PSScriptRoot\postgres.bat`" start"
if ($LASTEXITCODE -ne 0) { throw 'O PostgreSQL nao subiu. Veja logs\postgres.log.' }
$psql = Join-Path $pgsql 'bin\psql.exe'

# ---------- Senha do banco ----------
# A senha fica criptografada para o usuario do Windows (DPAPI). Com a pasta pgsql copiada de outro PC, ela nao
# abre aqui: libera o acesso local por um instante, grava uma senha nova desta maquina e fecha de novo.
Passo 'Senha do banco'
# No PowerShell 5.1, erro escrito por programa externo com 'Stop' derruba o script: aqui o erro e esperado.
$ErrorActionPreference = 'Continue'
$senha = (& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'db-senha.ps1') get 2>$null)
$okSenha = $false
if ($LASTEXITCODE -eq 0 -and $senha) {
  $env:PGPASSWORD = "$senha".Trim()
  & $psql -w -h localhost -U postgres -d postgres -Atqc 'SELECT 1' 2>$null | Out-Null
  $okSenha = ($LASTEXITCODE -eq 0)
}
$ErrorActionPreference = 'Stop'
if ($okSenha) { Write-Host '    ok.' } else {
  Write-Host '    a senha guardada nao abre este banco (pasta copiada de outro PC?): criando uma nova desta maquina...'
  $hba = Join-Path $pgsql 'data\pg_hba.conf'
  $hbaOrig = Get-Content $hba -Raw
  cmd /c "`"$PSScriptRoot\postgres.bat`" stop" | Out-Null
  try {
    [IO.File]::WriteAllText($hba, "host all postgres 127.0.0.1/32 trust`r`nhost all postgres ::1/128 trust`r`n" + $hbaOrig)
    cmd /c "`"$PSScriptRoot\postgres.bat`" start" | Out-Null
    $nova = (& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'db-senha.ps1') nova).Trim()
    Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue
    & $psql -w -h localhost -U postgres -d postgres -q -v ON_ERROR_STOP=1 -c "ALTER USER postgres WITH PASSWORD '$nova'" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Nao consegui trocar a senha do banco.' }
    $env:PGPASSWORD = $nova
  } finally {
    # Sempre volta o pg_hba original (sem o acesso livre), mesmo se algo falhar.
    cmd /c "`"$PSScriptRoot\postgres.bat`" stop" | Out-Null
    [IO.File]::WriteAllText($hba, $hbaOrig)
    cmd /c "`"$PSScriptRoot\postgres.bat`" start" | Out-Null
  }
  Write-Host '    senha nova criada e guardada criptografada.'
}

# ---------- 3. Tabelas ----------
Passo 'Tabelas do banco'
$temBanco = (& $psql -w -h localhost -U postgres -d postgres -Atq -c "SELECT 1 FROM pg_database WHERE datname='achadinhopro'").Trim()
if ($temBanco -ne '1') { & $psql -w -h localhost -U postgres -d postgres -q -c 'CREATE DATABASE achadinhopro' | Out-Null }
$temUser = (& $psql -w -h localhost -U postgres -d achadinhopro -Atq -c "SELECT 1 FROM information_schema.tables WHERE table_name='User'").Trim()
if ($temUser -eq '1') { Write-Host '    ja existem.' } else {
  $migs = Get-ChildItem (Join-Path $root 'apps\api\prisma\migrations') -Directory | Sort-Object Name
  foreach ($m in $migs) {
    $sql = Join-Path $m.FullName 'migration.sql'
    if (-not (Test-Path $sql)) { continue }
    & $psql -w -h localhost -U postgres -d achadinhopro -q -v ON_ERROR_STOP=1 -f $sql | Out-Null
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

if ($Completo) {
  # ---------- 6. Dados da outra maquina ----------
  # Banco sem nenhum usuario = instalacao nova: oferece o backup mais novo (pasta backups\ ou ao lado do projeto).
  Passo 'Dados (backup da outra maquina)'
  $usuarios = (& $psql -w -h localhost -U postgres -d achadinhopro -Atq -c 'SELECT count(*) FROM "User"').Trim()
  if ($usuarios -ne '0') { Write-Host "    o banco ja tem dados ($usuarios usuario(s)): nada a restaurar." } else {
    $zips = @(Get-ChildItem -Path (Join-Path $root 'backups'), $root, (Split-Path -Parent $root) -Filter 'ofertasdahora-*.zip' -File -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending)
    if ($zips.Count -eq 0) {
      Write-Host '    nenhum backup encontrado. Para trazer os dados depois: arraste o .zip do backup sobre o OfertasDaHora.bat.'
      Write-Host '    (Sem backup, o primeiro cadastro no painel vira o administrador.)'
    } else {
      $z = $zips[0]
      Write-Host "    achei: $($z.FullName) ($($z.LastWriteTime.ToString('dd/MM/yyyy HH:mm')))"
      $r = Read-Host '    Restaurar este backup agora? (S/N)'
      if ($r -match '^[sS]') {
        $env:RESTAURAR_SEM_PERGUNTA = '1'
        cmd /c "`"$PSScriptRoot\restaurar.bat`" `"$($z.FullName)`""
        Remove-Item Env:RESTAURAR_SEM_PERGUNTA -ErrorAction SilentlyContinue
        $restaurado = $true
      }
    }
  }

  # ---------- 7. Inicio automatico ----------
  Passo 'Inicio automatico com o Windows'
  $lnk = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs\Startup\OfertasDaHora.lnk'
  $exeApp = Join-Path $app 'OfertasDaHora.exe'
  if (Test-Path $lnk) { Write-Host '    ja estava ligado.' }
  elseif (Test-Path $exeApp) {
    $s = (New-Object -ComObject WScript.Shell).CreateShortcut($lnk)
    $s.TargetPath = $exeApp; $s.WorkingDirectory = $app; $s.Description = 'Robo das Ofertas em segundo plano'; $s.Save()
    Write-Host '    ligado: o sistema sobe sozinho ao ligar o PC (desliga no menu, opcao 6).'
  } else { Write-Host '    nao achei o OfertasDaHora.exe; ligue depois pelo menu, opcao 6.' }

  # ---------- 8. Subir e abrir o painel ----------
  Passo 'Ligando o sistema'
  if (-not $restaurado) { cmd /c "`"$PSScriptRoot\iniciar.bat`"" }
  $okPainel = $false
  foreach ($i in 1..60) {
    try { Invoke-WebRequest -UseBasicParsing 'http://127.0.0.1:3333/' -TimeoutSec 3 | Out-Null; $okPainel = $true; break } catch { Start-Sleep -Seconds 2 }
  }
  if ($okPainel) { Start-Process 'http://127.0.0.1:3333/' } else { Write-Host '    o painel ainda nao respondeu; veja logs\java.log. Abra depois: http://127.0.0.1:3333' -ForegroundColor Yellow }
}

Write-Host ''
Write-Host '================================================================' -ForegroundColor Green
Write-Host '  Computador configurado!' -ForegroundColor Green
Write-Host '  - Para trazer os dados de outra maquina: OfertasDaHora.bat > 4 Restaurar um backup'
Write-Host '  - Para ligar: OfertasDaHora.bat > 1 Iniciar   (painel em http://127.0.0.1:3333)'
Write-Host '  - Para subir sozinho ao ligar o PC: OfertasDaHora.bat > 6'
Write-Host '================================================================' -ForegroundColor Green
exit 0
