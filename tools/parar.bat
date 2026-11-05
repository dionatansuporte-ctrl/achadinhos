@echo off
chcp 65001 >nul
REM Robo das Ofertas (Java) - para o sistema. Uso: parar.bat [tudo]   - "tudo" desliga tambem o PostgreSQL.
setlocal
echo Parando o Robo das Ofertas...
REM Avisa o vigia (icone do OfertasDaHora.exe) que a parada e de proposito, para ele nao religar.
if not exist "%~dp0..\achadinho\dados" mkdir "%~dp0..\achadinho\dados"
echo parado > "%~dp0..\achadinho\dados\PARADO"
REM Para o vigia (icone) e o sistema: os dois sao java/javaw rodando o achadinho.jar.
powershell -NoProfile -ExecutionPolicy Bypass -Command "Get-CimInstance Win32_Process -Filter \"Name='java.exe' or Name='javaw.exe'\" | Where-Object { $_.CommandLine -like '*achadinho.jar*' } | ForEach-Object { Write-Host ('  parando ' + $_.ProcessId); Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }"
if /i not "%~1"=="tudo" (echo Pronto. O PostgreSQL continua ligado. & exit /b 0)
echo Desligando o PostgreSQL...
call "%~dp0postgres.bat" stop
if errorlevel 1 (
  echo   O desligamento normal nao terminou; encerrando os processos do PostgreSQL deste projeto...
  powershell -NoProfile -ExecutionPolicy Bypass -Command "$bin = [IO.Path]::GetFullPath('%~dp0..\..\pgsql\bin'); Get-CimInstance Win32_Process -Filter \"Name='postgres.exe'\" | Where-Object { ($_.CommandLine -replace '/','\') -like ('*' + $bin + '*') } | ForEach-Object { Write-Host ('  parando ' + $_.ProcessId); Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }"
)
echo Pronto. Tudo parado: sistema e PostgreSQL.
exit /b 0
