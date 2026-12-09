@echo off
chcp 65001 >nul
setlocal EnableDelayedExpansion
title Robo das Ofertas - restaurar backup
REM Versao sem Node (2026-11-05): restaura um backup (do menu ou da tela Backups) no sistema em Java.
REM Uso: restaurar.bat [arquivo.zip]  - sem argumento usa o backup mais novo de backups\
for %%I in ("%~dp0..") do set "ROOT=%%~fI"
if not defined PGSQL_DIR for %%I in ("%ROOT%\..\pgsql") do set "PGSQL_DIR=%%~fI"
if not exist "%PGSQL_DIR%\bin\psql.exe" set "PGSQL_DIR=%ROOT%\pgsql"
if not exist "%PGSQL_DIR%\bin\psql.exe" (echo   ERRO: nao achei o PostgreSQL em "%PGSQL_DIR%\bin". & pause & exit /b 2)

echo ================================================================
echo   Robo das Ofertas - RESTAURAR BACKUP
echo ================================================================
echo.
echo  Isto substitui o banco de dados, as credenciais (.env), as sessoes
echo  do WhatsApp e o historico das importacoes desta instalacao pelo
echo  conteudo do backup.
echo.

set "ZIP=%~1"
if "%ZIP%"=="" (
  for /f "delims=" %%F in ('dir /b /o-d "%ROOT%\backups\ofertasdahora-*.zip" 2^>nul') do if not defined ZIP set "ZIP=%ROOT%\backups\%%F"
)
if "%ZIP%"=="" (echo Nenhum backup encontrado em backups\. Arraste o arquivo .zip sobre o OfertasDaHora.bat. & pause & exit /b 1)
if not exist "%ZIP%" (echo Arquivo nao encontrado: %ZIP% & pause & exit /b 1)
echo Backup escolhido: %ZIP%
echo.
REM O instalador (configurar.ps1 -Completo) ja perguntou, e so oferece com o banco vazio.
if "%RESTAURAR_SEM_PERGUNTA%"=="1" goto restaurar
set /p OK="Digite SIM para continuar: "
if /i not "%OK%"=="SIM" (echo Cancelado. & pause & exit /b 0)
:restaurar

echo.
echo [1/5] Parando o sistema...
call "%~dp0parar.bat" >nul

echo [2/5] Extraindo...
set "TMPD=%TEMP%\ofertasdahora-restore-%RANDOM%"
mkdir "%TMPD%" >nul 2>&1
"%SystemRoot%\System32\tar.exe" -xf "%ZIP%" -C "%TMPD%"
if not exist "%TMPD%\db.sql" (echo O zip nao tem db.sql. Backup invalido. & pause & exit /b 1)

echo [3/5] Restaurando credenciais (.env), sessoes do WhatsApp e historico...
REM Enquanto a migracao nao termina, o Java le o .env e as sessoes de apps\api (mesmo lugar de antes).
if not exist "%ROOT%\apps\api" mkdir "%ROOT%\apps\api"
if exist "%TMPD%\config\api.env" copy /y "%TMPD%\config\api.env" "%ROOT%\apps\api\.env" >nul
if exist "%TMPD%\config\achadinho.env" copy /y "%TMPD%\config\achadinho.env" "%ROOT%\achadinho\.env" >nul
if exist "%TMPD%\wa-auth" (
  rmdir /s /q "%ROOT%\apps\api\.wa-auth" >nul 2>&1
  xcopy /e /i /q /y "%TMPD%\wa-auth" "%ROOT%\apps\api\.wa-auth" >nul
)
if exist "%TMPD%\wa-sessions" for /d %%D in ("%TMPD%\wa-sessions\*") do (
  rmdir /s /q "%ROOT%\apps\api\%%~nxD" >nul 2>&1
  xcopy /e /i /q /y "%%~fD" "%ROOT%\apps\api\%%~nxD" >nul
)
if exist "%TMPD%\achadinho-dados" (
  rmdir /s /q "%ROOT%\achadinho\dados" >nul 2>&1
  xcopy /e /i /q /y "%TMPD%\achadinho-dados" "%ROOT%\achadinho\dados" >nul
)
if exist "%TMPD%\cache" (
  rmdir /s /q "%ROOT%\apps\api\.cache" >nul 2>&1
  xcopy /e /i /q /y "%TMPD%\cache" "%ROOT%\apps\api\.cache" >nul
)

echo [4/5] Ligando o PostgreSQL e restaurando o banco...
cd /d "%ROOT%"
call "%~dp0postgres.bat" start
if errorlevel 1 (echo O PostgreSQL nao subiu. Veja logs\postgres.log e rode de novo. & pause & exit /b 1)
REM Senha do banco DESTA maquina (apps\api\.db-secret). O db.sql ja traz DROP/CREATE de cada tabela.
call "%~dp0db-env.bat"
"%PGSQL_DIR%\bin\psql.exe" -w -h localhost -U postgres -d achadinhopro -v ON_ERROR_STOP=0 -q -f "%TMPD%\db.sql" >nul
if errorlevel 1 (echo   Aviso: o psql reportou erros; confira se o sistema abre normalmente.)

echo [5/5] Limpando e subindo o sistema...
rmdir /s /q "%TMPD%" >nul 2>&1
call "%~dp0iniciar.bat"
echo.
echo ================================================================
echo   Restaurado! Painel: http://127.0.0.1:3333
echo   Se o WhatsApp pedir QR de novo, escaneie em Canais.
echo ================================================================
pause
endlocal
